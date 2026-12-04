package mtg.ai;

import mage.abilities.Ability;
import mage.cards.Cards;
import mage.game.Game;
import mage.game.GameException;
import mage.game.TwoPlayerDuelType;
import mage.game.events.PlayerQueryEvent;
import mage.game.match.MatchImpl;
import mage.game.match.MatchOptions;
import mage.game.match.MatchPlayer;
import mage.player.human.HumanPlayer;
import mage.player.human.PlayerResponse;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Opt-in unrated, local practice game type. Only the configured bot seat searches. */
public final class LobbySearchMatch extends MatchImpl {
    public static final String NAME = "Checkpoint Search Duel";
    private static final String RESULTS = "mtgAiPrioritySearch";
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
        var bot = new BotPlayer(source, settings);
        players.set(botSeat, new MatchPlayer(players.get(botSeat), bot));
        var game = new SearchDuel(options.getAttackOption(), options.getRange(),
                options.getMulliganType().getMulligan(options.getFreeMulligans()), 60,
                options.isCustomStartLifeEnabled() ? options.getCustomStartLife() : 20,
                options.isCustomStartHandSizeEnabled() ? options.getCustomStartHandSize() : 7);
        game.setStartMessage(createGameStartMessage());
        initGame(game);
        // GameController installs its network listener afterwards. Only the
        // bot's own pending priority query gets the whitelisted score DTO.
        game.addPlayerQueryEventListener(event -> bot.addScores(game, event));
        games.add(game);
    }

    private static final class BotPlayer extends HumanPlayer {
        private final Settings settings;
        private transient boolean firstPriorityPrompt;

        BotPlayer(HumanPlayer source, Settings settings) {
            super(source, new PlayerResponse());
            this.settings = settings;
        }

        @Override public boolean priority(Game game) {
            if (game.isSimulation() || !getId().equals(getTurnControlledBy())) return super.priority(game);
            ActionSearch.enable(true);
            firstPriorityPrompt = true;
            try {
                return ActionSearch.within(game, "priority", new ReplayFailureCapture.Operation("priority", getId(), null, null),
                        () -> DecisionPlayer.inContext(getId(), null, null, null, "priority", () -> super.priority(game)));
            } finally {
                firstPriorityPrompt = false;
                ActionSearch.enable(false);
            }
        }

        @Override public boolean putCardsOnTopOfLibrary(Cards cards, Game game, Ability source, boolean anyOrder) {
            var seen = SearchKnowledge.visible(game, getId());
            boolean result = super.putCardsOnTopOfLibrary(cards, game, source, anyOrder);
            if (result && cards != null && game instanceof SearchDuel duel) {
                duel.knowledge.rememberTop(game, getId(), cards, seen, anyOrder);
            }
            return result;
        }

        void addScores(Game game, PlayerQueryEvent event) {
            if (!firstPriorityPrompt || !getId().equals(event.getPlayerId())) return;
            firstPriorityPrompt = false;
            var root = ActionSearch.root();
            if (root == null || root.liveGame != game || event.getQueryType() != PlayerQueryEvent.QueryType.SELECT
                    || !getId().equals(getTurnControlledBy())) return;
            Map<String, Object> result;
            try {
                ActionSearch.rememberQuery(root, event);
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
