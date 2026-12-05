package mtg.ai;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import mage.cards.ExpansionSet;
import mage.cards.Sets;
import mage.cards.decks.DeckCardInfo;
import mage.cards.decks.DeckCardLists;
import mage.constants.ManaType;
import mage.game.match.MatchOptions;
import mage.interfaces.MageClient;
import mage.interfaces.callback.ClientCallback;
import mage.players.PlayerType;
import mage.players.net.UserData;
import mage.remote.Connection;
import mage.remote.SessionImpl;
import mage.utils.MageVersion;
import mage.view.GameView;
import mage.view.TableClientMessage;
import mage.view.TableView;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Headless XMage client: one bot account and one ordinary lobby duel over stdio. */
public final class LobbyBot implements MageClient {
    private static final Gson JSON = new Gson();
    private final PrintStream wire;
    private final SessionImpl session = new SessionImpl(this);
    private final ScheduledExecutorService keepalive = Executors.newSingleThreadScheduledExecutor(task -> {
        var thread = new Thread(task, "XMage lobby keepalive");
        thread.setDaemon(true);
        return thread;
    });
    private final MageVersion version = new MageVersion(LobbyBot.class);
    private volatile UUID tableId;
    private volatile UUID gameId;
    private volatile boolean nativeDecisions;
    private String username;

    private LobbyBot(PrintStream wire) {
        this.wire = wire;
    }

    public static void main(String[] args) throws Exception {
        var wire = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        System.setOut(System.err);
        var diagnostics = new org.apache.log4j.ConsoleAppender(
                new org.apache.log4j.PatternLayout("%p %c - %m%n"), "System.err");
        org.apache.log4j.BasicConfigurator.configure(diagnostics);
        org.apache.log4j.Logger.getRootLogger().setLevel(org.apache.log4j.Level.WARN);
        new LobbyBot(wire).run();
    }

    private void run() throws Exception {
        try (var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            for (String line; (line = input.readLine()) != null; ) {
                var command = JsonParser.parseString(line).getAsJsonObject();
                String requestId = text(command, "requestId", "");
                String action = command.get("action").getAsString();
                try {
                    var data = execute(action, command.getAsJsonObject("args"));
                    var reply = new JsonObject();
                    reply.addProperty("type", "result");
                    reply.addProperty("requestId", requestId);
                    reply.addProperty("ok", true);
                    reply.add("data", JSON.toJsonTree(data));
                    send(reply);
                } catch (Exception ex) {
                    System.err.println(action + ": " + ex);
                    send(Map.of("type", "result", "requestId", requestId, "ok", false,
                            "error", String.valueOf(ex.getMessage())));
                }
            }
        } finally {
            disconnect();
        }
    }

    private void disconnect() {
        keepalive.shutdownNow();
        session.connectStop(false, false);
    }

    private Object execute(String action, JsonObject args) throws Exception {
        if (action.equals("validateDeck")) {
            return deck(args.getAsJsonObject("deck"));
        }
        if (action.equals("connect")) {
            if (username != null) throw new IllegalStateException("Bot already logged in");
            Connection connection = new Connection();
            String host = args.get("host").getAsString();
            // SessionImpl's localhost alias tries the machine's LAN address first.
            if (host.equalsIgnoreCase("localhost")) host = "127.0.0.1";
            if (host.contains(":") && !host.startsWith("[")) host = "[" + host + "]";
            connection.setHost(host);
            connection.setPort(args.get("port").getAsInt());
            connection.setUsername(args.get("username").getAsString());
            connection.setPassword(text(args, "password", ""));
            connection.setUserIdStr(UUID.randomUUID().toString());
            connection.setProxyType(Connection.ProxyType.NONE);
            connection.setUserData(UserData.getDefaultUserDataView());
            require(session.connectStart(connection), "XMage login failed");
            username = connection.getUsername();
            // Native decisions bypass XMage RPCs. Keep the lobby seat alive even
            // when the bot is thinking or waiting on the other player.
            keepalive.scheduleWithFixedDelay(session::ping, 0, 20, TimeUnit.SECONDS);
            return null;
        }
        if (action.equals("disconnect")) {
            disconnect();
            return null;
        }
        if (username == null || !session.isConnected()) throw new IllegalStateException("XMage session is not connected");
        return switch (action) {
            case "createTable" -> {
                if (tableId != null) throw new IllegalStateException("Bot already created its table");
                String gameType = text(args, "gameType", "Two Player Duel");
                if (!List.of("Two Player Duel", "Checkpoint Search Duel", "Checkpoint Recording Duel",
                        "Checkpoint Search Recording Duel").contains(gameType)) {
                    throw new IllegalArgumentException("Unsupported bot game type: " + gameType);
                }
                if (session.getGameTypes().stream().noneMatch(type -> type.getName().equals(gameType))) {
                    throw new IllegalStateException("XMage server does not advertise " + gameType + "; check its game plugins");
                }
                MatchOptions options = new MatchOptions(args.get("name").getAsString(), gameType, false);
                options.setDeckType(args.get("deckType").getAsString());
                options.getPlayerTypes().addAll(List.of(PlayerType.HUMAN, PlayerType.HUMAN));
                options.setWinsNeeded(1);
                options.setQuitRatio(100); // Practice duels should not exclude players for prior disconnects.
                options.setSpectatorsAllowed(false);
                TableView table = session.createTable(session.getMainRoomId(), options);
                require(table != null, "Cannot create duel table");
                tableId = table.getTableId();
                yield Map.of("tableId", tableId);
            }
            case "joinTable" -> {
                require(session.joinTable(session.getMainRoomId(), ownTable(args), username, PlayerType.HUMAN,
                        1, deck(args.getAsJsonObject("deck")), ""), "Cannot seat bot at its table (check deck legality)");
                yield null;
            }
            case "getTables" -> session.getTables(session.getMainRoomId()).stream()
                    .filter(table -> table.getTableId().equals(tableId))
                    .map(table -> Map.of("tableId", table.getTableId(), "tableState", table.getTableState())).toList();
            case "startMatch" -> require(session.startMatch(session.getMainRoomId(), ownTable(args)), "Cannot start match");
            case "removeTable" -> require(session.removeTable(session.getMainRoomId(), ownTable(args)), "Cannot remove bot table");
            case "finishNativeGame" -> {
                synchronized (this) {
                    ownTable(args);
                    ownGame(args);
                    if (!nativeDecisions) throw new IllegalStateException("Not a native lobby game");
                    tableId = null;
                    gameId = null;
                    nativeDecisions = false;
                }
                yield null;
            }
            case "joinGame" -> {
                nativeDecisions = args.has("nativeDecisions") && args.get("nativeDecisions").getAsBoolean();
                yield require(session.joinGame(ownGame(args)), "Cannot open bot game");
            }
            case "sendPlayerBoolean" -> require(session.sendPlayerBoolean(ownGame(args), args.get("value").getAsBoolean()), action);
            case "sendPlayerInteger" -> require(session.sendPlayerInteger(ownGame(args), args.get("value").getAsInt()), action);
            case "sendPlayerString" -> require(session.sendPlayerString(ownGame(args), args.get("value").getAsString()), action);
            case "sendPlayerUUID" -> require(session.sendPlayerUUID(ownGame(args), uuid(args, "value")), action);
            case "sendPlayerManaType" -> require(session.sendPlayerManaType(ownGame(args), uuid(args, "playerId"),
                    ManaType.valueOf(args.get("manaType").getAsString())), action);
            default -> throw new IllegalArgumentException("Unsupported bot action: " + action);
        };
    }

    private UUID ownTable(JsonObject args) {
        var id = uuid(args, "tableId");
        if (!id.equals(tableId)) throw new IllegalArgumentException("Not the bot's table");
        return id;
    }

    private UUID ownGame(JsonObject args) {
        var id = uuid(args, "gameId");
        if (!id.equals(gameId)) throw new IllegalArgumentException("Not the bot's game");
        return id;
    }

    private Object require(boolean ok, String message) {
        if (!ok) {
            String detail = session.getLastError();
            throw new IllegalStateException(detail == null || detail.isBlank() ? message : message + ": " + detail);
        }
        return null;
    }

    private static UUID uuid(JsonObject args, String key) {
        return UUID.fromString(args.get(key).getAsString());
    }

    private static String text(JsonObject args, String key, String fallback) {
        return args.has(key) && !args.get(key).isJsonNull() ? args.get(key).getAsString() : fallback;
    }

    private static DeckCardLists deck(JsonObject raw) {
        var deck = new DeckCardLists();
        deck.setName(text(raw, "name", "Checkpoint deck"));
        var sets = Sets.getInstance().values().stream()
                .sorted(Comparator.comparing((ExpansionSet set) -> set.getSetType().isModernLegal()).reversed()
                        .thenComparing(ExpansionSet::getReleaseDate, Comparator.reverseOrder())
                        .thenComparing(ExpansionSet::getCode)).toList();
        deck.setCards(deckZone(raw, "cards", sets));
        deck.setSideboard(deckZone(raw, "sideboard", sets));
        if (deck.getCards().isEmpty()) throw new IllegalArgumentException("Bot deck must have a main deck");
        return deck;
    }

    private static List<DeckCardInfo> deckZone(JsonObject raw, String key, List<ExpansionSet> sets) {
        var result = new ArrayList<DeckCardInfo>();
        if (!raw.has(key)) return result;
        for (var entry : raw.getAsJsonArray(key)) {
            var row = entry.getAsJsonObject();
            String name = row.get("cardName").getAsString();
            String setCode = text(row, "setCode", "");
            String number = text(row, "cardNumber", "");
            int amount = row.has("amount") ? row.get("amount").getAsInt() : 1;
            if (amount < 1) throw new IllegalArgumentException("Invalid amount for " + name);
            DeckCardInfo found = null;
            for (var set : sets) {
                if (!setCode.isEmpty() && !set.getCode().equalsIgnoreCase(setCode)) continue;
                for (var card : set.getSetCardInfo()) {
                    if (card.getName().equalsIgnoreCase(name) && (number.isEmpty() || card.getCardNumber().equals(number))) {
                        found = new DeckCardInfo(card.getName(), card.getCardNumber(), set.getCode(), amount);
                        break;
                    }
                }
                if (found != null) break;
            }
            if (found == null) throw new IllegalArgumentException("No XMage printing found for " + name);
            result.add(found);
        }
        return result;
    }

    private synchronized void send(Object data) {
        wire.println(JSON.toJson(data));
    }

    @Override public MageVersion getVersion() { return version; }
    @Override public void onNewConnection() { }
    @Override public void connected(String message) { }
    @Override public void showMessage(String message) { System.err.println(message); }
    @Override public void showError(String message) { System.err.println(message); }
    @Override public void disconnected(boolean reconnect, boolean keepSession) {
        if (reconnect) send(Map.of("type", "disconnected", "message", "XMage connection lost"));
    }

    @Override
    public synchronized void onCallback(ClientCallback callback) {
        String method = callback.getMethod().name();
        UUID objectId = callback.getObjectId();
        boolean startGame = method.equals("START_GAME");
        if (nativeDecisions && !startGame) return;
        if (objectId == null || (!startGame && (!objectId.equals(gameId)
                || !(method.startsWith("GAME_") || method.equals("END_GAME_INFO"))))) return;
        try {
            callback.decompressData();
            Object data = callback.getData();
            if (startGame) {
                if (!(data instanceof TableClientMessage start) || tableId == null
                        || !tableId.equals(start.getCurrentTableId())) return;
                gameId = start.getGameId();
            }
            if (data instanceof GameView game) data = Map.of("gameView", game);
            if (data == null) data = Map.of();
            send(Map.of("type", "event", "method", method, "objectId", objectId, "data", data));
        } catch (Exception ex) {
            send(Map.of("type", "error", "message", "Cannot decode " + method + ": " + ex));
        }
    }
}
