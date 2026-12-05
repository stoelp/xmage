package mtg.ai;

import com.google.gson.Gson;
import com.google.gson.JsonParser;
import mage.cards.decks.Deck;
import mage.players.Player;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** Private per-duel transport for the same bot protocol used by the direct engine. */
final class LobbyNativeSession {
    private static final Gson JSON = new Gson();
    private final SocketChannel socket;
    private final EngineMain engine;
    private final AtomicBoolean closed = new AtomicBoolean();

    LobbyNativeSession(Path path, SearchDuel game, DecisionPlayer bot, Deck botDeck, Player human, Deck humanDeck) throws IOException {
        if (!path.isAbsolute()) throw new IOException("Native lobby socket path must be absolute");
        socket = SocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            socket.connect(UnixDomainSocketAddress.of(path));
            // Avoid Channels holding a selectable channel's shared blocking lock during reads.
            var reads = new ReadableByteChannel() {
                public int read(ByteBuffer buffer) throws IOException { return socket.read(buffer); }
                public boolean isOpen() { return socket.isOpen(); }
                public void close() throws IOException { socket.close(); }
            };
            var input = new BufferedReader(new InputStreamReader(Channels.newInputStream(reads), StandardCharsets.UTF_8));
            var config = JsonParser.parseString(input.readLine()).getAsJsonObject();
            engine = EngineMain.attachLobby(game, bot, botDeck, human, humanDeck, config, this::send);
            send(EngineMain.map("type", "ready", "schemaVersion", 1, "engineVersion", "1.4.63",
                    "gameId", game.getId(), "playerId", bot.getId()));
            var reader = new Thread(() -> read(input), "XMage native lobby commands");
            reader.setDaemon(true);
            reader.start();
        } catch (IOException | RuntimeException ex) {
            socket.close();
            throw ex;
        }
    }

    private synchronized void send(Map<String, Object> frame) {
        var bytes = StandardCharsets.UTF_8.encode(JSON.toJson(frame) + "\n");
        try {
            while (bytes.hasRemaining()) socket.write(bytes);
        } catch (IOException ex) { throw new UncheckedIOException(ex); }
    }

    private void read(BufferedReader input) {
        try {
            for (String line; (line = input.readLine()) != null;) {
                engine.lobbyCommand(JsonParser.parseString(line).getAsJsonObject());
            }
        } catch (IOException | RuntimeException ex) {
            if (!closed.get()) org.apache.log4j.Logger.getLogger(LobbyNativeSession.class).warn("Native lobby bot disconnected", ex);
        } finally {
            close(false);
            try { socket.close(); } catch (IOException ignored) { }
        }
    }

    void close(boolean finished) {
        if (!closed.compareAndSet(false, true)) return;
        try { engine.closeLobby(finished); }
        finally {
            // After a terminal event the bot closes the channel, so an in-flight
            // answer RPC can still send its acknowledgement.
            if (!finished) try { socket.close(); } catch (IOException ignored) { }
        }
    }
}
