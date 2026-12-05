package mtg.ai;

import mage.game.Game;
import mage.game.GameException;
import mage.game.TwoPlayerDuel;
import mage.game.TwoPlayerDuelType;
import mage.game.match.MatchImpl;
import mage.game.match.MatchOptions;
import mage.game.match.MatchPlayer;
import mage.player.human.HumanPlayer;
import mage.player.human.PlayerResponse;

import java.io.IOException;
import java.nio.file.Path;

/** Opt-in unrated, local practice game type. Only the configured bot seat searches. */
public final class LobbySearchMatch extends MatchImpl {
    public static final String NAME = "Checkpoint Search Duel";
    public static final String RECORD = "Checkpoint Recording Duel";
    public static final String SEARCH_RECORD = "Checkpoint Search Recording Duel";
    private static final org.apache.log4j.Logger LOG = org.apache.log4j.Logger.getLogger(LobbySearchMatch.class);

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

    private LobbyHumanRecorder recorder;
    private LobbyNativeSession nativeSession;

    public LobbySearchMatch(MatchOptions options) {
        super(options);
    }

    @Override public void startGame() throws GameException {
        if (options.isRated() || options.getWinsNeeded() != 1 || options.isLimited()) {
            throw new GameException("Checkpoint search requires an unrated, single-game constructed duel");
        }
        String username = System.getenv().getOrDefault("MTG_AI_LOBBY_BOT_USERNAME", "CheckpointBot");
        int botSeat = -1;
        for (int i = 0; i < players.size(); i++) {
            if (players.get(i).getName().equalsIgnoreCase(username)) botSeat = i;
        }
        if (players.size() != 2 || botSeat < 0 || !(players.get(botSeat).getPlayer() instanceof HumanPlayer source)
                || players.stream().anyMatch(seat -> !seat.getPlayer().isHuman())) {
            throw new GameException("Checkpoint search requires two human seats including " + username);
        }
        boolean search = !options.getGameType().equals(RECORD);
        boolean record = !options.getGameType().equals(NAME);
        String socket = System.getenv().getOrDefault("MTG_AI_NATIVE_LOBBY_SOCKET", "");
        if (search && socket.isBlank()) throw new GameException("Checkpoint search requires a native lobby session");
        DecisionPlayer bot = search ? new NativeBotPlayer(source) : new DecisionPlayer(source, new PlayerResponse());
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
        var mulligan = search ? EngineMain.lobbyMulligan() : options.getMulliganType().getMulligan(options.getFreeMulligans());
        int life = options.isCustomStartLifeEnabled() ? options.getCustomStartLife() : 20;
        int hand = options.isCustomStartHandSizeEnabled() ? options.getCustomStartHandSize() : 7;
        var game = search ? new SearchDuel(options.getAttackOption(), options.getRange(), mulligan, 60, life, hand)
                          : new TwoPlayerDuel(options.getAttackOption(), options.getRange(), mulligan, 60, life, hand);
        game.setStartMessage(createGameStartMessage());
        initGame(game);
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
        if (search) {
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
}
