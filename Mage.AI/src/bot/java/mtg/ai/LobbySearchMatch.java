package mtg.ai;

import com.google.gson.Gson;
import mage.abilities.SpellAbility;
import mage.game.Game;
import mage.game.GameException;
import mage.game.TwoPlayerDuel;
import mage.game.TwoPlayerDuelType;
import mage.game.events.PlayerQueryEvent;
import mage.game.match.MatchImpl;
import mage.game.match.MatchOptions;
import mage.game.match.MatchPlayer;
import mage.player.human.HumanPlayer;
import mage.player.human.PlayerResponse;

import java.io.IOException;
import java.io.Serializable;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Opt-in unrated, local practice game type. Only the configured bot seat searches. */
public final class LobbySearchMatch extends MatchImpl {
    public static final String NAME = "Checkpoint Search Duel";
    public static final String RECORD = "Checkpoint Recording Duel";
    public static final String SEARCH_RECORD = "Checkpoint Search Recording Duel";
    private static final String RESULTS = "mtgAiPrioritySearch";
    private static final String PAYMENT = "mtgAiNativePayment";
    private static final Gson JSON = new Gson();
    private static final org.apache.log4j.Logger LOG = org.apache.log4j.Logger.getLogger(LobbySearchMatch.class);
    // Public material evaluation, used on server-side simulation leaves only.
    private static final double[] LEAF_WEIGHTS = {0, .85, .45, .05, .40, .12, 2.8, .90, .45, .18, -.03, .04};

    public static final class Type extends TwoPlayerDuelType {
        public Type() {
            name = NAME;
            sideboardingAllowed = false;
        }
        @Override public Type copy() { return new Type(); }
    }

    public static final class RecordingType extends TwoPlayerDuelType {
        public RecordingType() { name = RECORD; sideboardingAllowed = false; }
        @Override public RecordingType copy() { return new RecordingType(); }
    }

    public static final class SearchRecordingType extends TwoPlayerDuelType {
        public SearchRecordingType() { name = SEARCH_RECORD; sideboardingAllowed = false; }
        @Override public SearchRecordingType copy() { return new SearchRecordingType(); }
    }

    private record Settings(String username, int nodes, int depth, int millis, int samples, int workers, int batch)
            implements Serializable {
        static Settings load() {
            String user = System.getenv().getOrDefault("MTG_AI_LOBBY_BOT_USERNAME", "CheckpointBot");
            if (user.isBlank()) throw new IllegalArgumentException("MTG_AI_LOBBY_BOT_USERNAME must not be blank");
            return new Settings(user, setting("NODES", 512, 16, 4096), setting("DEPTH", 4, 1, 8),
                    setting("MS", 2000, 100, 5000), setting("SAMPLES", 2, 1, 8),
                    setting("WORKERS", 3, 1, 16), setting("BATCH_SIZE", 8, 1, 64));
        }
        private static int setting(String key, int fallback, int min, int max) {
            String name = "MTG_AI_LOBBY_SEARCH_" + key;
            String value = System.getenv(name);
            if (value == null) return fallback;
            try {
                int parsed = Integer.parseInt(value);
                if (parsed >= min && parsed <= max) return parsed;
            } catch (NumberFormatException ignored) { }
            throw new IllegalArgumentException(name + " must be an integer in " + min + ".." + max);
        }
    }

    private final Settings settings = Settings.load();
    private LobbyHumanRecorder recorder;
    private LobbyNativeSession nativeSession;

    public LobbySearchMatch(MatchOptions options) {
        super(options);
    }

    @Override public void startGame() throws GameException {
        if (options.isRated() || options.getWinsNeeded() != 1 || options.isLimited()) {
            throw new GameException("Checkpoint search requires an unrated, single-game constructed duel");
        }
        int botSeat = -1;
        for (int i = 0; i < players.size(); i++) {
            if (players.get(i).getName().equalsIgnoreCase(settings.username())) botSeat = i;
        }
        if (players.size() != 2 || botSeat < 0 || !(players.get(botSeat).getPlayer() instanceof HumanPlayer source)
                || players.stream().anyMatch(seat -> !seat.getPlayer().isHuman())) {
            throw new GameException("Checkpoint search requires two human seats including " + settings.username());
        }
        boolean search = !options.getGameType().equals(RECORD);
        boolean record = !options.getGameType().equals(NAME);
        String socket = System.getenv().getOrDefault("MTG_AI_NATIVE_LOBBY_SOCKET", "");
        boolean nativePlay = search && !socket.isBlank();
        DecisionPlayer bot = nativePlay ? new NativeBotPlayer(source) : new BotPlayer(source, settings, search);
        players.set(botSeat, new MatchPlayer(players.get(botSeat), bot));
        int humanSeat = 1 - botSeat;
        Path output = null;
        if (record) {
            String user = System.getenv().getOrDefault("MTG_AI_LOBBY_HUMAN_USERNAME", "");
            String directory = System.getenv().getOrDefault("MTG_AI_LOBBY_HUMAN_RECORDING_DIR", "");
            if (user.isBlank() || directory.isBlank() || !players.get(humanSeat).getName().equalsIgnoreCase(user)
                    || !(players.get(humanSeat).getPlayer() instanceof HumanPlayer human)) {
                throw new GameException("Recording requires the server's explicitly configured human account and recording directory");
            }
            output = Path.of(directory);
            recorder = new LobbyHumanRecorder(human);
            players.set(humanSeat, new MatchPlayer(players.get(humanSeat), recorder));
        }
        var mulligan = nativePlay ? EngineMain.lobbyMulligan() : options.getMulliganType().getMulligan(options.getFreeMulligans());
        int life = options.isCustomStartLifeEnabled() ? options.getCustomStartLife() : 20;
        int hand = options.isCustomStartHandSizeEnabled() ? options.getCustomStartHandSize() : 7;
        var game = search ? new SearchDuel(options.getAttackOption(), options.getRange(), mulligan, 60, life, hand)
                          : new TwoPlayerDuel(options.getAttackOption(), options.getRange(), mulligan, 60, life, hand);
        game.setStartMessage(createGameStartMessage());
        initGame(game);
        // GameController installs its network listener afterwards. Only the
        // bot's own pending priority query gets the whitelisted score DTO.
        if (bot instanceof BotPlayer legacy) game.addPlayerQueryEventListener(event -> legacy.observe(game, event));
        if (record) {
            try {
                recorder.start(game, getPlayer(recorder.getId()).getDeck(), options.getDeckType(), output);
            } catch (IOException | RuntimeException ex) {
                LOG.error("Cannot start human recording", ex);
                throw new GameException("Cannot start human recording: " + ex.getMessage());
            }
            var recording = recorder;
            game.addPlayerQueryEventListener(event -> recording.observe(game, event));
        }
        if (nativePlay) {
            var opponent = players.get(humanSeat);
            try {
                nativeSession = new LobbyNativeSession(Path.of(socket), (SearchDuel) game, bot,
                        players.get(botSeat).getDeck(), opponent.getPlayer(), opponent.getDeck());
            } catch (IOException | RuntimeException ex) {
                LOG.error("Cannot attach checkpoint to native lobby duel", ex);
                throw new GameException("Cannot attach checkpoint to native lobby duel: " + ex.getMessage());
            }
        }
        games.add(game);
    }

    @Override public void endGame() {
        if (recorder != null && getGame() != null) recorder.finish(getGame());
        if (nativeSession != null) {
            try { nativeSession.close(true); }
            catch (RuntimeException ex) { LOG.warn("Cannot deliver native lobby result", ex); }
        }
        super.endGame();
    }

    private static final class NativeBotPlayer extends DecisionPlayer {
        NativeBotPlayer(HumanPlayer source) { super(source, new PlayerResponse()); }

        private <T> T nativeSearch(Game game, java.util.function.Supplier<T> action) {
            if (game.isSimulation()) return action.get();
            ActionSearch.enable(true);
            ActionSearch.enableCastFilter(true);
            try { return action.get(); }
            finally { ActionSearch.enable(false); ActionSearch.enableCastFilter(false); }
        }

        @Override public boolean priority(Game game) { return nativeSearch(game, () -> super.priority(game)); }
        @Override public boolean chooseMulligan(Game game) { return nativeSearch(game, () -> super.chooseMulligan(game)); }
        @Override public void selectAttackers(Game game, java.util.UUID actor) {
            nativeSearch(game, () -> { super.selectAttackers(game, actor); return null; });
        }
        @Override public void selectBlockers(mage.abilities.Ability ability, Game game, java.util.UUID actor) {
            nativeSearch(game, () -> { super.selectBlockers(ability, game, actor); return null; });
        }
    }

    private static final class BotPlayer extends DecisionPlayer {
        private final Settings settings;
        private final boolean search;
        private final transient PlayerResponse botResponse;
        private transient PlayerQueryEvent pending;
        private transient boolean firstPriorityPrompt;

        BotPlayer(HumanPlayer source, Settings settings, boolean search) {
            this(source, settings, search, new PlayerResponse());
        }

        private BotPlayer(HumanPlayer source, Settings settings, boolean search, PlayerResponse response) {
            super(source, response);
            this.botResponse = response;
            this.settings = settings;
            this.search = search;
        }

        @Override public boolean priority(Game game) {
            if (game.isSimulation() || !getId().equals(getTurnControlledBy())) return super.priority(game);
            ActionSearch.enable(true);
            firstPriorityPrompt = search;
            try {
                return super.priority(game);
            } finally {
                firstPriorityPrompt = false;
                ActionSearch.enable(false);
            }
        }

        @Override protected void prepareForResponse(Game game) {
            pending = null;
            super.prepareForResponse(game);
        }

        @Override protected void waitForResponse(Game game) {
            super.waitForResponse(game);
            var event = pending;
            pending = null;
            var root = ActionSearch.root();
            if (event == null || root == null || root.liveGame != game) return;
            if (botResponse.getUUID() != null) ActionSearch.record(root, event, "sendPlayerUUID", botResponse.getUUID().toString());
            else if (botResponse.getBoolean() != null) ActionSearch.record(root, event, "sendPlayerBoolean", botResponse.getBoolean());
            else if (botResponse.getManaType() != null && getId().equals(botResponse.getManaPlayerId()))
                ActionSearch.record(root, event, "sendPlayerManaType", botResponse.getManaType().name());
            else if (botResponse.getInteger() != null) ActionSearch.record(root, event, "sendPlayerInteger", botResponse.getInteger());
            else if (botResponse.getString() != null) ActionSearch.record(root, event, "sendPlayerString", botResponse.getString());
        }

        void observe(Game game, PlayerQueryEvent event) {
            if (!getId().equals(event.getPlayerId()) || !getId().equals(getTurnControlledBy())) return;
            var root = ActionSearch.root();
            if (root != null && root.liveGame == game) {
                pending = event;
                ActionSearch.rememberQuery(root, event);
            }
            if (event.getQueryType() == PlayerQueryEvent.QueryType.PLAY_MANA) attachPayment(game, event);
            if (!firstPriorityPrompt) return;
            firstPriorityPrompt = false;
            if (root == null || root.liveGame != game || event.getQueryType() != PlayerQueryEvent.QueryType.SELECT) return;
            Map<String, Object> result;
            try {
                SearchModel.WEIGHTS.set(LEAF_WEIGHTS);
                result = ActionSearch.search(game, event, settings.nodes(), settings.depth(), settings.millis(),
                        settings.samples(), "ismcts", settings.batch(), settings.workers(), null);
            } catch (ActionSearch.Cut | RuntimeException ex) {
                LOG.debug("Checkpoint priority search did not complete", ex);
                return;
            } finally {
                SearchModel.WEIGHTS.remove();
            }
            event.getOptions().put(RESULTS, scoreView(result));
        }

        private void attachPayment(Game game, PlayerQueryEvent event) {
            var payment = DecisionPlayer.paymentContext(getId());
            if (payment == null || event.getOptions() == null) return;
            var ability = payment.ability();
            var unpaid = payment.unpaid();
            var menu = paymentMenu(ability, unpaid, game);
            var decision = EngineMain.map("provenance", "engine", "actorId", getId(), "observerId", getId(),
                    "purpose", "mana_payment", "paymentRemaining", unpaid.getUnpaid().getText(),
                    "source", EngineMain.map("sourceId", ability.getSourceId(), "abilityType", ability.getAbilityType()),
                    "paymentOptions", EngineMain.map("provenance", "engine", "sourceIds", menu.sources(),
                            "poolTypes", menu.types(), "playerId", getId()));
            var spell = ability instanceof SpellAbility ? game.getStack().getSpell(ability.getSourceId()) : null;
            if ((spell != null && !spell.isResolving()) || ActionSearch.manaCostActivation(ability)) {
                var proof = menu.poolOnly()
                        ? new ActionSearch.PaymentProof(PaymentOptions.verifiedPoolTypes(game, getId(), ability, unpaid,
                            menu.types(), null).stream().map(t -> new ActionSearch.Answer("sendPlayerManaType", t)).toList(), List.of())
                        : ActionSearch.paymentProof(game, event, ActionSearch.menu(game, event).stream()
                            .filter(a -> !a.equals(new ActionSearch.Answer("sendPlayerBoolean", false))).toList(), null, true);
                if (!proof.verified().isEmpty()) decision.put("verifiedPaymentActions", proof.verified().stream().map(ActionSearch.Answer::dto).toList());
                if (!proof.deadEnds().isEmpty()) decision.put("deadEndPaymentActions", proof.deadEnds().stream().map(ActionSearch.Answer::dto).toList());
                if (proof.planned() != null) decision.put("plannedPayment", proof.planned().dto());
            }
            event.getOptions().put(PAYMENT, JSON.toJson(decision));
        }
    }

    /** Serialize only compared root answers, never a game snapshot, replay, or hidden world. */
    static HashMap<String, Serializable> scoreView(Map<String, Object> result) {
        var rows = new ArrayList<HashMap<String, Serializable>>();
        Object candidates = result.getOrDefault("rootVisitCandidates", result.get("candidates"));
        if (candidates instanceof List<?> list) for (Object candidate : list) {
            if (!(candidate instanceof Map<?, ?> row)
                    || !(row.get("action") instanceof String action)
                    || !(action.equals("sendPlayerUUID") || action.equals("sendPlayerBoolean") || action.equals("sendPlayerString"))
                    || !(row.get("comparablePairedRounds") instanceof Number rounds) || rounds.intValue() < 1
                    || !(row.get("comparableMeanValue") instanceof Number score) || !Double.isFinite(score.doubleValue())) continue;
            Object value = row.get("value");
            if (!(value instanceof String || value instanceof Boolean || value instanceof Integer)) continue;
            var dto = new HashMap<String, Serializable>();
            dto.put("action", action);
            dto.put("value", (Serializable) value);
            dto.put("score", score.doubleValue());
            rows.add(dto);
        }
        var view = new HashMap<String, Serializable>();
        view.put("version", 1);
        view.put("nodes", result.get("evaluatedNodes") instanceof Number nodes ? nodes.intValue() : 0);
        view.put("scores", rows);
        return view;
    }
}
