package mtg.ai;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import mage.cards.decks.Deck;
import mage.constants.Zone;
import mage.game.Game;
import mage.game.events.PlayerQueryEvent;
import mage.player.human.HumanPlayer;
import mage.player.human.PlayerResponse;
import mage.view.AbilityPickerView;
import mage.view.CardsView;
import mage.view.GameView;
import mage.view.PermanentView;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** Observes only one opted-in seat's prompts and consumed human responses. */
final class LobbyHumanRecorder extends HumanPlayer {
    private static final Gson JSON = new Gson();
    private static final org.apache.log4j.Logger LOG = org.apache.log4j.Logger.getLogger(LobbyHumanRecorder.class);
    private transient Path file;
    private transient JsonObject pending;
    private transient UUID liveId;
    private long sequence;
    private final PlayerResponse recordedResponse;

    LobbyHumanRecorder(HumanPlayer source) {
        this(source, new PlayerResponse());
    }

    private LobbyHumanRecorder(HumanPlayer source, PlayerResponse response) {
        super(source, response);
        this.recordedResponse = response;
    }

    void start(Game game, Deck deck, String deckType, Path directory) throws IOException {
        Files.createDirectories(directory);
        Path output = directory.resolve("human-" + game.getId() + ".jsonl");
        if (directory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.createFile(output, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } else {
            Files.createFile(output);
        }
        var main = deck.getCards().stream().map(card -> card.getName()).sorted().toList();
        var sideboard = deck.getSideboard().stream().map(card -> card.getName()).sorted().toList();
        Files.writeString(output, JSON.toJson(Map.of("type", "header", "schemaVersion", 1, "source", "human-lobby",
                "gameId", game.getId(), "playerId", getId(), "startedAt", Instant.now().toString(),
                "deckType", deckType, "mainDeck", main, "sideboard", sideboard)) + "\n", StandardOpenOption.APPEND);
        liveId = game.getId();
        file = output;
        LOG.info("Recording opted-in XMage seat to " + file);
    }

    void observe(Game game, PlayerQueryEvent event) {
        if (file == null || !getId().equals(event.getPlayerId()) || !getId().equals(getTurnControlledBy())
                || !getPlayersUnderYourControl().isEmpty() || event.getQueryType() == PlayerQueryEvent.QueryType.PERSONAL_MESSAGE) return;
        pending = null;
        try {
            var view = new GameView(game.getState(), game, getId(), null);
            if (getId().equals(game.getState().getPriorityPlayerId())) {
                view.setCanPlayObjects(getPlayableObjects(game, Zone.ALL));
            }
            var prompt = new JsonObject();
            prompt.addProperty("queryType", event.getQueryType().name());
            prompt.addProperty("message", event.getMessage());
            prompt.addProperty("required", event.isRequired());
            prompt.addProperty("min", event.getMin());
            prompt.addProperty("max", event.getMax());
            prompt.add("options", JSON.toJsonTree(event.getOptions()));
            prompt.add("targets", JSON.toJsonTree(event.getTargets()));
            prompt.add("choice", JSON.toJsonTree(event.getChoice()));
            prompt.add("messages", JSON.toJsonTree(event.getMessages()));
            if (event.getCards() != null) {
                prompt.add("cardsView1", JSON.toJsonTree(new CardsView(game, event.getCards().getCards(game), getId(), true)));
            } else if (event.getPerms() != null) {
                var cards = new CardsView();
                for (var permanent : event.getPerms()) {
                    cards.put(permanent.getId(), new PermanentView(permanent, game.getCard(permanent.getId()), getId(), game));
                }
                prompt.add("cardsView1", JSON.toJsonTree(cards));
            }
            if (event.getAbilities() != null) {
                prompt.add("choices", JSON.toJsonTree(new AbilityPickerView(view, null, event.getAbilities(),
                        event.getMessage()).getChoices()));
                if (event.getQueryType() == PlayerQueryEvent.QueryType.PICK_ABILITY) {
                    prompt.add("cardsView1", JSON.toJsonTree(new CardsView(event.getAbilities(), game)));
                }
            } else if (event.getModes() != null) {
                prompt.add("choices", JSON.toJsonTree(new AbilityPickerView(view, event.getModes(), event.getMessage()).getChoices()));
            }
            if (event.getPile1() != null) prompt.add("cardsView1", JSON.toJsonTree(new CardsView(game, event.getPile1(), getId())));
            if (event.getPile2() != null) prompt.add("cardsView2", JSON.toJsonTree(new CardsView(game, event.getPile2(), getId())));
            var observation = new JsonObject();
            var gameView = JSON.toJsonTree(view).getAsJsonObject();
            // Client settings and user identifiers are unrelated to the decision.
            for (var player : gameView.getAsJsonArray("players")) player.getAsJsonObject().remove("userData");
            observation.add("game", gameView);
            observation.add("prompt", prompt);
            pending = observation;
        } catch (RuntimeException ex) {
            LOG.warn("Cannot capture human prompt", ex);
        }
    }

    @Override protected void prepareForResponse(Game game) {
        pending = null;
        super.prepareForResponse(game);
    }

    @Override protected void waitForResponse(Game game) {
        super.waitForResponse(game);
        var observation = pending;
        pending = null;
        var response = recordedResponse;
        if (observation == null || file == null || !game.getId().equals(liveId) || !response.hasAnswer()) return;
        var answer = new JsonObject();
        if (response.getUUID() != null) set(answer, "sendPlayerUUID", response.getUUID());
        else if (response.getBoolean() != null) set(answer, "sendPlayerBoolean", response.getBoolean());
        else if (response.getManaType() != null && getId().equals(response.getManaPlayerId())) {
            set(answer, "sendPlayerManaType", response.getManaType());
            answer.add("playerId", JSON.toJsonTree(response.getManaPlayerId()));
        } else if (response.getInteger() != null) set(answer, "sendPlayerInteger", response.getInteger());
        else if (response.getString() != null) set(answer, "sendPlayerString", response.getString());
        else return;
        observation.addProperty("type", "move");
        observation.addProperty("sequence", ++sequence);
        observation.add("response", answer);
        append(observation);
    }

    private static void set(JsonObject answer, String action, Object value) {
        answer.addProperty("action", action);
        answer.add("value", JSON.toJsonTree(value));
    }

    void finish(Game game) {
        if (file == null || !game.getId().equals(liveId)) return;
        String outcome = hasWon() ? "win" : hasDrew() ? "draw" : hasLost() ? "loss" : "unknown";
        append(Map.of("type", "end", "moves", sequence, "outcome", outcome));
        file = null;
        pending = null;
    }

    private void append(Object row) {
        try {
            Files.writeString(file, JSON.toJson(row) + "\n", StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException ex) {
            LOG.error("Recording disabled after write failure: " + file, ex);
            file = null;
        }
    }
}
