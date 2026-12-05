package mtg.ai;

import com.google.gson.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import mage.abilities.*;
import mage.abilities.costs.Cost;
import mage.cards.*;
import mage.cards.decks.*;
import mage.cards.repository.*;
import mage.constants.*;
import mage.game.*;
import mage.game.events.*;
import mage.game.mulligan.LondonMulligan;
import mage.game.stack.StackObject;
import mage.player.ai.*;
import mage.players.Player;
import mage.target.Target;
import mage.view.*;
import mage.collectors.DataCollectorServices;

/** Local engine host. stdin/stdout are framed JSON; no network client or server. */
public final class EngineMain {
    private static final Gson JSON = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();
    private static final PrintStream WIRE = System.out;
    private static final OpeningMulligan OPENING_MULLIGAN=OpeningMulligan.parse(System.getenv("MTG_AI_MULLIGAN_KEEP_THRESHOLDS"));
    private static final java.lang.reflect.Field WATCHERS = watchersField();
    private static java.lang.reflect.Field watchersField() {
        try {
            var field=GameState.class.getDeclaredField("watchers");
            field.setAccessible(true);return field;
        } catch(ReflectiveOperationException ex) {
            throw new IllegalStateException("Expected XMage watcher map",ex);
        }
    }
    private final String sessionId;
    private final SearchPolicyBridge.Cache sharedPolicyCache;
    private final java.util.function.Consumer<Map<String,Object>> output;
    private EngineMain(String sessionId,SearchPolicyBridge.Cache sharedPolicyCache) {
        this(sessionId,sharedPolicyCache,EngineMain::send);
    }
    private EngineMain(String sessionId,SearchPolicyBridge.Cache sharedPolicyCache,
                       java.util.function.Consumer<Map<String,Object>> output) {
        this.sessionId=sessionId;this.sharedPolicyCache=sharedPolicyCache;this.output=output;
    }
    private void emit(Map<String,Object> frame) {
        if(sessionId!=null) frame.put("sessionId",sessionId);
        output.accept(frame);
    }
    private final AtomicLong revision = new AtomicLong();
    private final Map<Integer,Pending> pending = new ConcurrentHashMap<>();
    private final Map<Integer,Player> players = new LinkedHashMap<>();
    private final Map<UUID,List<Map<String,Object>>> registeredLands = new LinkedHashMap<>();
    private final Map<UUID,Map<String,Integer>> registeredCreatureTypes = new LinkedHashMap<>();

    static String creatureManaType(Game game,Player player,Ability context,Collection<String> offered,
                                   Map<String,Integer> deckTypes) {
        if(context==null || context.getSourceId()==null || offered.isEmpty()) return null;
        var land=game.getObject(context.getSourceId());
        if(land==null || !land.isLand(game) || land.getAbilities().stream()
                .noneMatch(a -> a instanceof mage.abilities.mana.ConditionalAnyColorManaAbility)) return null;
        var demand=new TreeMap<String,Integer>();
        if(deckTypes!=null) demand.putAll(deckTypes);
        for(var id:player.getHand()) {
            var card=game.getCard(id);
            if(card==null || !card.isCreature(game)) continue;
            var mana=card.getManaCost().getMana();
            if(mana.getWhite()+mana.getBlue()+mana.getBlack()+mana.getRed()+mana.getGreen()==0) continue;
            for(var type:card.getSubtype(game)) if(type.getSubTypeSet()==SubTypeSet.CreatureType)
                demand.merge(type.toString(),6,Integer::sum);
        }
        return demand.entrySet().stream().filter(e -> offered.contains(e.getKey()) && e.getValue()>0)
            .max(Map.Entry.<String,Integer>comparingByValue().thenComparing(Map.Entry.comparingByKey(Comparator.reverseOrder())))
            .map(Map.Entry::getKey).orElse(null);
    }
    private volatile Game game;
    private volatile Thread worker;
    private boolean logCastProbes;
    private int actionSearchNodes,actionSearchDepth,actionSearchMs,actionSearchSamples;
    private Set<Integer> searchSlots=Set.of(0,1);
    private String actionSearchMethod="ismcts";
    private int actionSearchBatchSize=8;
    private static final int DEFAULT_ACTION_SEARCH_WORKERS=3;
    private int actionSearchWorkers=DEFAULT_ACTION_SEARCH_WORKERS;
    private final SearchLeafBridge leafBridge=new SearchLeafBridge(this::emit);
    private SearchPolicyBridge policyBridge=new SearchPolicyBridge(this::emit);
    private boolean externalSearchLeaves, unifiedSearch, deferActionSearch;
    private int[] valueVectorBuckets;
    private final Map<String,CompletableFuture<SearchRequest>> searchRequests=new ConcurrentHashMap<>();
    private double[] searchValueWeights=new double[SearchModel.SIZE];
    private double[] searchPolicyWeights=new double[SearchModel.ACTION_SIZE];
    private double[] searchResidualWeights=new double[SearchModel.RESIDUAL_SIZE];
    private final Map<Integer,double[]> playerSearchModels=new LinkedHashMap<>();
    static final class GameFailure {
        private final java.util.concurrent.atomic.AtomicReference<String> error=new java.util.concurrent.atomic.AtomicReference<>();
        void observe(TableEvent event) {
            if(event.getEventType()==TableEvent.EventType.ERROR)
                error.compareAndSet(null,Objects.toString(event.getMessage(),"Native game error"));
        }
        void check() {
            if(error.get()!=null) throw new IllegalStateException("Invalid game outcome after engine error: "+error.get());
        }
    }
    static void validateOutcome(GameFailure failure,Game game,Player player) {
        failure.check();
        if(!game.checkIfGameIsOver() || !(player.hasWon()||player.hasLost()||player.hasDrew()))
            throw new IllegalStateException("Engine ended without a terminal outcome");
    }
    private record SearchRequest(String requestId,List<ActionSearch.Answer> actions,int workers) {}
    private record Pending(String id,long revision,PlayerQueryEvent event,Player player,Map<String,Object> paymentOptions,ActionSearch.Root searchRoot) {}
    static Map<String,Object> map(Object... pairs) {
        Map<String,Object> m=new LinkedHashMap<>();
        for(int i=0;i<pairs.length;i+=2) m.put((String)pairs[i],pairs[i+1]); return m;
    }
    static synchronized void send(Map<String,Object> frame) {
        if("searchPolicyBinary".equals(frame.get("type"))) {
            sendBinaryPolicy(frame);
        } else WIRE.println(JSON.toJson(frame));
        WIRE.flush();
    }
    @SuppressWarnings("unchecked")
    private static void sendBinaryPolicy(Map<String,Object> frame) {
        var rows=(List<Map<String,Object>>)frame.get("observations");
        var payloads=new byte[rows.size()][];
        long total=0;
        for(int i=0;i<rows.size();i++) {
            payloads[i]=(byte[])rows.get(i).get("ids");
            total+=payloads[i].length;
        }
        // Bound the framed read on the client; unusually large requests can still use JSON.
        if(total>16*1024*1024) {
            frame.put("type","searchPolicy");
            for(int i=0;i<rows.size();i++) rows.get(i).put("ids",Base64.getEncoder().encodeToString(payloads[i]));
            WIRE.println(JSON.toJson(frame));
        } else {
            for(int i=0;i<rows.size();i++) rows.get(i).put("ids",payloads[i].length);
            WIRE.println(JSON.toJson(frame));
            for(byte[] payload:payloads) WIRE.writeBytes(payload);
        }
    }
    public static void main(String[] args) throws Exception {
        // Engine libraries may print diagnostics; never mix those into the wire.
        System.setOut(System.err);
        var diagnostics=new org.apache.log4j.ConsoleAppender(
            new org.apache.log4j.PatternLayout("%p %c - %m%n"), "System.err");
        diagnostics.addFilter(new NativeLogFilter());
        org.apache.log4j.BasicConfigurator.configure(diagnostics);
        org.apache.log4j.Logger.getRootLogger().setLevel(org.apache.log4j.Level.WARN);
        DataCollectorServices.init(false,false);
        // A cancelled first scan can contain Forest but still lack other sets.
        // Only reuse a database whose complete scan succeeded. Serialize setup
        // across JVMs sharing this build's cache; game execution stays separate.
        try(var channel=FileChannel.open(Path.of(".card-scan.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE);
            var lock=channel.lock()) {
            Path marker=Path.of(".card-scan-complete-1.4.63");
            if(!Files.isRegularFile(marker) || CardRepository.instance.findCard("Forest",true)==null) {
                List<String> errors=new ArrayList<>();
                CardScanner.scan(errors);
                if(!errors.isEmpty()) throw new IllegalStateException("Card scan failed: "+String.join("; ",errors));
                Files.writeString(marker,"complete\n");
            } else CardScanner.scanned=true;
        }
        // TokenRepository.init lazily mutates shared lists and indexes without
        // synchronization. Finish it on the host thread before any game worker
        // can read helper emblems or token images (and before advertising ready).
        TokenRepository.instance.init();
        var sharedPolicyCache=SearchPolicyBridge.Cache.shared();
        EngineMain host=new EngineMain(null,sharedPolicyCache);
        Map<String,EngineMain> sessions=new LinkedHashMap<>();
        send(map("type","ready","schemaVersion",1,"engineVersion","1.4.63","multiplexedSessions",true));
        try (BufferedReader in=new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8))) {
            String line;
            while ((line=in.readLine())!=null) {
                JsonObject command;
                try { command=JsonParser.parseString(line).getAsJsonObject(); }
                catch (RuntimeException ex) { throw new IllegalArgumentException("Invalid command JSON",ex); }
                String requestId=command.has("requestId")?command.get("requestId").getAsString():null;
                String sessionId=command.has("sessionId")?command.get("sessionId").getAsString():null;
                EngineMain target=host;
                try {
                    String action=command.get("action").getAsString();
                    if(action.equals("close") && sessionId==null) break;
                    if(sessionId!=null) {
                        target=sessions.get(sessionId);
                        if(target==null && action.equals("start")) {
                            target=new EngineMain(sessionId,sharedPolicyCache);
                            sessions.put(sessionId,target);
                        }
                        if(target==null) throw new IllegalArgumentException("Unknown session");
                    }
                    if(action.equals("closeSession")) {
                        if(sessionId==null) throw new IllegalArgumentException("Session id required");
                        target.closeOpponents();
                        if(target.worker!=null) target.worker.interrupt();
                        sessions.remove(sessionId);
                    } else if (action.equals("start")) target.start(command.getAsJsonObject("args"),requestId);
                    else if (action.equals("cardNameCatalog")) target.emit(map("type","result","requestId",requestId,
                        "ok",true,"data",map("names",CardRepository.instance.getNames())));
                    else if (action.equals("searchDecision")) target.requestSearch(command.getAsJsonObject("args"),requestId);
                    else if (action.equals("searchLeafResult")) target.leafBridge.complete(command.getAsJsonObject("args"));
                    else if (action.equals("searchPolicyResult")) target.policyBridge.complete(command.getAsJsonObject("args"));
                    else if (action.startsWith("sendPlayer")) {
                        target.respond(action,command.getAsJsonObject("args"));
                        target.emit(map("type","result","requestId",requestId,"ok",true));
                    } else throw new IllegalArgumentException("Unsupported direct-engine command: "+action);
                } catch (Exception ex) {
                    Map<String,Object> frame=commandFailure(requestId,ex);
                    if(sessionId!=null) frame.put("sessionId",sessionId);
                    send(frame);
                }
            }
        } finally {
            host.closeOpponents();
            for(EngineMain session:sessions.values()) session.closeOpponents();
            System.exit(0);
        }
    }
    static Map<String,Object> commandFailure(String requestId,Exception failure) {
        // Keep diagnostics off the JSON wire; never dump command arguments.
        failure.printStackTrace(System.err);
        return map("type","result","requestId",requestId,"ok",false,"error",failure.toString());
    }
    private void closeOpponents() {
        // join() is not interruptible: release unpublished/failed responses on
        // session shutdown without leaving a game worker parked on its gate.
        searchRequests.values().forEach(gate -> gate.complete(null));searchRequests.clear();
        Set<Player> owned=Collections.newSetFromMap(new IdentityHashMap<>());
        owned.addAll(players.values());
        if(game!=null) owned.addAll(game.getPlayers().values());
        for(Player player:owned) if(player instanceof BoundedMctsPlayer mcts) mcts.close();
    }
    private void configure(JsonObject config) {
        logCastProbes=config.has("recordingVerbosity") && config.get("recordingVerbosity").getAsString().equals("full");
        deferActionSearch=config.has("deferActionSearch") && config.get("deferActionSearch").getAsBoolean();
        externalSearchLeaves=config.has("externalSearchLeaves") && config.get("externalSearchLeaves").getAsBoolean();
        unifiedSearch=config.has("unifiedSearch") && config.get("unifiedSearch").getAsBoolean();
        if(unifiedSearch && !externalSearchLeaves) throw new IllegalArgumentException("Unified search requires external inference");
        valueVectorBuckets=null;
        List<UUID> frozenModelIds=null;
        boolean binaryPolicy=false;
        if(unifiedSearch && !config.has("valueFeatureVectors"))
            throw new IllegalArgumentException("Unified search requires packed feature bucket counts");
        if(config.has("valueFeatureVectors")) {
            var vectors=config.getAsJsonObject("valueFeatureVectors");
            if(!unifiedSearch) throw new IllegalArgumentException("Feature vectors require unified search");
            var buckets=vectors.getAsJsonArray("buckets");
            if(buckets.size()!=2) throw new IllegalArgumentException("Expected vector settings for two slots");
            valueVectorBuckets=new int[2];
            for(int slot=0;slot<2;slot++) {
                int count=buckets.get(slot).getAsInt();
                if(count<2 || count>1048576) throw new IllegalArgumentException("Invalid value vector bucket count");
                valueVectorBuckets[slot]=count;
            }
            if(vectors.has("binaryPolicy")) {
                var flag=vectors.get("binaryPolicy");
                if(!flag.isJsonPrimitive() || !flag.getAsJsonPrimitive().isBoolean())
                    throw new IllegalArgumentException("Invalid binary policy transport flag");
                binaryPolicy=flag.getAsBoolean();
            }
            if(vectors.has("modelIds")) {
                var ids=vectors.getAsJsonArray("modelIds");
                if(ids.size()!=2) throw new IllegalArgumentException("Expected frozen model IDs for two slots");
                frozenModelIds=new ArrayList<>(2);
                for(var id:ids) {
                    if(!id.isJsonPrimitive() || !id.getAsJsonPrimitive().isString())
                        throw new IllegalArgumentException("Invalid frozen model ID");
                    String token=id.getAsString();UUID uuid=UUID.fromString(token);
                    if(!uuid.toString().equals(token)) throw new IllegalArgumentException("Invalid frozen model ID");
                    frozenModelIds.add(uuid);
                }
            }
        }
        playerSearchModels.clear();
        if(config.has("searchModels")) {
            var models=config.getAsJsonArray("searchModels");
            if(models.size()!=2) throw new IllegalArgumentException("Expected two player search models");
            for(int slot=0;slot<2;slot++) {
                var row=models.get(slot).getAsJsonArray();
                if(row.size()!=SearchModel.SIZE+SearchModel.ACTION_SIZE
                        && row.size()!=SearchModel.SIZE+SearchModel.ACTION_SIZE+SearchModel.RESIDUAL_SIZE)
                    throw new IllegalArgumentException("Invalid player search model dimensions");
                double[] weights=new double[row.size()];
                for(int i=0;i<weights.length;i++) {
                    weights[i]=row.get(i).getAsDouble();
                    if(!Double.isFinite(weights[i]) || Math.abs(weights[i])>100) throw new IllegalArgumentException("Invalid player search weights");
                }
                playerSearchModels.put(slot,weights);
            }
        }
        searchValueWeights=new double[SearchModel.SIZE];
        searchPolicyWeights=new double[SearchModel.ACTION_SIZE];
        searchResidualWeights=new double[SearchModel.RESIDUAL_SIZE];
        if(config.has("searchModel")) {
            var weights=config.getAsJsonArray("searchModel");
            if(weights.size()!=SearchModel.SIZE+SearchModel.ACTION_SIZE
                    && weights.size()!=SearchModel.SIZE+SearchModel.ACTION_SIZE+SearchModel.RESIDUAL_SIZE)
                throw new IllegalArgumentException("Invalid search model dimensions");
            for(int i=0;i<weights.size();i++) {
                double value=weights.get(i).getAsDouble();
                if(!Double.isFinite(value) || Math.abs(value)>100)
                    throw new IllegalArgumentException("Invalid search value weights");
                if(i<SearchModel.SIZE) searchValueWeights[i]=value;
                else if(i<SearchModel.SIZE+SearchModel.ACTION_SIZE) searchPolicyWeights[i-SearchModel.SIZE]=value;
                else searchResidualWeights[i-SearchModel.SIZE-SearchModel.ACTION_SIZE]=value;
            }
        }
        searchSlots=new HashSet<>();
        if(config.has("searchSlots")) {
            for(var value:config.getAsJsonArray("searchSlots")) {
                if(!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()
                        || !Set.of("0","1").contains(value.getAsString()) || !searchSlots.add(value.getAsInt()))
                    throw new IllegalArgumentException("Search slots must be distinct player slots 0 or 1");
            }
        } else searchSlots.addAll(Set.of(0,1));
        actionSearchNodes=config.has("actionSearchNodes")?config.get("actionSearchNodes").getAsInt():0;
        actionSearchDepth=config.has("actionSearchDepth")?config.get("actionSearchDepth").getAsInt():4;
        actionSearchMs=config.has("actionSearchMs")?config.get("actionSearchMs").getAsInt():2000;
        actionSearchSamples=config.has("actionSearchSamples")?config.get("actionSearchSamples").getAsInt():2;
        actionSearchMethod=config.has("actionSearchMethod")?config.get("actionSearchMethod").getAsString():"ismcts";
        actionSearchBatchSize=config.has("actionSearchBatchSize")?config.get("actionSearchBatchSize").getAsInt():8;
        actionSearchWorkers=config.has("actionSearchWorkers")?config.get("actionSearchWorkers").getAsInt():DEFAULT_ACTION_SEARCH_WORKERS;
        if(actionSearchWorkers<1 || actionSearchWorkers>64) throw new IllegalArgumentException("Search workers must be 1..64");
        if(!actionSearchMethod.equals("ismcts") || actionSearchBatchSize<1 || actionSearchBatchSize>64)
            throw new IllegalArgumentException("Invalid action search method or batch size");
        if(actionSearchNodes<0 || actionSearchNodes>1024 || actionSearchDepth<1 || actionSearchDepth>8 || actionSearchMs<1 || actionSearchMs>10000
                || actionSearchSamples<1 || actionSearchSamples>8)
            throw new IllegalArgumentException("Invalid action search limits: nodes 0..1024, depth 1..8, time 1..10000 ms, samples 1..8");
        // Without stable snapshot IDs, never reuse predictions across games or slots.
        if(binaryPolicy && frozenModelIds==null)
            throw new IllegalArgumentException("Binary policy transport requires frozen model IDs");
        policyBridge=frozenModelIds==null?new SearchPolicyBridge(this::emit)
            :new SearchPolicyBridge(this::emit,sharedPolicyCache,frozenModelIds,binaryPolicy);
    }
    private void start(JsonObject config,String requestId) throws Exception {
        int opponentNodes=config.has("opponentSearchNodes")?config.get("opponentSearchNodes").getAsInt():0;
        int opponentMs=config.has("opponentSearchMs")?config.get("opponentSearchMs").getAsInt():250;
        if(opponentNodes<0 || opponentNodes>1024 || opponentMs<1 || opponentMs>2000)
            throw new IllegalArgumentException("Invalid opponent search limits: nodes 0..1024, time 1..2000 ms");
        if (worker!=null && worker.isAlive()) worker.join(1000);
        if (worker!=null && worker.isAlive()) throw new IllegalStateException("A game is already running");
        closeOpponents();
        configure(config);
        pending.clear(); players.clear(); registeredLands.clear(); registeredCreatureTypes.clear(); revision.set(0);
        game=new SearchDuel(MultiplayerAttackOption.LEFT,RangeOfInfluence.ONE,
            OPENING_MULLIGAN==null?new LondonMulligan(0):new SearchLondonMulligan(),60,20,7);
        GameOptions options=new GameOptions(); options.rollbackTurnsAllowed=false;
        game.setGameOptions(options);
        JsonArray rows=config.getAsJsonArray("players");
        if(rows.size()!=2) throw new IllegalArgumentException("Exactly two players required");
        List<Integer> order=new ArrayList<>();
        var matchOptions=new mage.game.match.MatchOptions("Direct training", "Two Player Duel", false);
        matchOptions.setWinsNeeded(1);
        var match=new TwoPlayerMatch(matchOptions);
        for(JsonElement element:config.getAsJsonArray("seatOrder")) order.add(element.getAsInt());
        if (!new HashSet<>(order).equals(Set.of(0,1)) || order.size()!=2) throw new IllegalArgumentException("Invalid seats");
        var ownDeckContexts=new HashMap<UUID,DeckContext>();
        for(int slot:order) {
            JsonObject row=rows.get(slot).getAsJsonObject(); String kind=row.get("kind").getAsString();
            String name=row.get("name").getAsString(); Player p;
            switch(kind) {
                case "agent": p=new DecisionPlayer(name); break;
                case "mad": p=new ComputerPlayerControllableProxy(name,RangeOfInfluence.ALL,2); break;
                case "monte-carlo": p=new BoundedMctsPlayer(name,RangeOfInfluence.ALL,2,opponentNodes,opponentMs); break;
                default: throw new IllegalArgumentException("Unknown player kind: "+kind);
            }
            if(row.has(DeckContext.KEY)) {
                if(!(p instanceof DecisionPlayer)) throw new IllegalArgumentException("Own-deck context is agent-only");
                ownDeckContexts.put(p.getId(),DeckContext.parse(row.getAsJsonObject(DeckContext.KEY)));
            }
            Deck deck=deck(row.getAsJsonObject("deck"));
            mage.cards.decks.DeckValidator validator;
            switch(config.get("deckType").getAsString()) {
                case "Constructed - Legacy": validator=new mage.deck.Legacy(); break;
                case "Constructed - Modern": validator=new mage.deck.Modern(); break;
                case "Constructed - Vintage": validator=new mage.deck.Vintage(); break;
                case "Constructed - Freeform": validator=new mage.deck.Freeform(); break;
                default: throw new IllegalArgumentException("Unsupported constructed format");
            }
            if(!validator.validate(deck)) throw new IllegalArgumentException("Invalid "+config.get("deckType")+" deck for "+name+": "+validator.getErrorsListSorted());
            registerDeck(p,deck);
            game.loadCards(deck.getCards(),p.getId()); game.loadCards(deck.getSideboard(),p.getId());
            game.addPlayer(p,deck); match.addPlayer(p,deck); players.put(slot,p);
        }
        ((SearchDuel)game).deckContexts(ownDeckContexts);
        if(config.has("evaluationSeed")) {
            var duel=(SearchDuel)game;duel.evaluationSeed=config.get("evaluationSeed").getAsLong();
            var slots=new HashMap<UUID,Integer>();
            players.forEach((slot,player) -> slots.put(player.getId(),slot));
            duel.evaluationSlots(slots);
        }
        if(config.has("startingSlot")) {
            int slot=config.get("startingSlot").getAsInt();
            if(!players.containsKey(slot)) throw new IllegalArgumentException("Invalid starting slot");
            game.setStartingPlayerId(players.get(slot).getId());
        }
        game.addPlayerQueryEventListener(event -> query(event));
        GameFailure failure=new GameFailure();
        game.addTableEventListener(failure::observe);
        emit(map("type","result","requestId",requestId,"ok",true,"data",map("gameId",game.getId(),
            "players",players.entrySet().stream().map(e -> map("slot",e.getKey(),"playerId",e.getValue().getId())).toList())));
        boolean richFeatures=(config.has("richSearchFeatures") && config.get("richSearchFeatures").getAsBoolean()) ||
            valueVectorBuckets!=null;
        worker=new Thread(() -> {
            try {
                if(richFeatures) RichSearchFeatures.ENABLED.add(game.getId());
                ActionSearch.enable(actionSearchNodes>0);
                ActionSearch.enableCastFilter(true);
                game.start(null);
                // XMage can swallow errors and manufacture a technical winner.
                // Never report or learn that winner as a genuine terminal result.
                failure.check();
                for(var entry:players.entrySet()) if(entry.getValue() instanceof DecisionPlayer) {
                    Player p=game.getPlayer(entry.getValue().getId());
                    validateOutcome(failure,game,p);
                    emit(map("type","event","slot",entry.getKey(),"method","END_GAME_INFO","objectId",game.getId(),
                        "data",map("gameView",view(p.getId()),"clientPlayer",map("playerId",p.getId()),
                                   "won",p.hasWon(),"lost",p.hasLost(),"draw",p.hasDrew())));
                }
            } catch(Throwable ex) {
                ex.printStackTrace(System.err);
                emit(map("type","error","message",ex.toString()));
            } finally {
                RichSearchFeatures.ENABLED.remove(game.getId());
                ActionSearch.enable(false);ActionSearch.enableCastFilter(false);pending.clear();
            }
        },"GAME direct-engine");
        worker.start();
    }
    private void registerDeck(Player player, Deck deck) {
        registeredLands.put(player.getId(),registeredLandProfile(deck));
        var types=new TreeMap<String,Integer>();
        for(Card card:deck.getCards()) if(card.getCardTypeForDeckbuilding().contains(CardType.CREATURE))
            for(var type:card.getSubtype()) if(type.getSubTypeSet()==mage.constants.SubTypeSet.CreatureType)
                types.merge(type.toString(),1,Integer::sum);
        registeredCreatureTypes.put(player.getId(),types);
    }

    static EngineMain attachLobby(SearchDuel duel, DecisionPlayer bot, Deck botDeck, Player human, Deck humanDeck,
                                  JsonObject config, java.util.function.Consumer<Map<String,Object>> output) {
        var engine=new EngineMain(null,SearchPolicyBridge.Cache.shared(),output);
        engine.configure(config);
        if(!engine.unifiedSearch || !engine.deferActionSearch || engine.actionSearchNodes==0 || !engine.searchSlots.equals(Set.of(0)))
            throw new IllegalArgumentException("Expected unified deferred search for only the bot seat");
        engine.game=duel;
        engine.players.put(0,bot); engine.players.put(1,human);
        engine.registerDeck(bot,botDeck);engine.registerDeck(human,humanDeck);
        if(config.has(DeckContext.KEY)) duel.deckContexts(Map.of(bot.getId(),DeckContext.parse(config.getAsJsonObject(DeckContext.KEY))));
        RichSearchFeatures.ENABLED.add(duel.getId());
        duel.addPlayerQueryEventListener(event -> {
            var actor=duel.getPlayer(event.getPlayerId());
            if(actor!=null && bot.getId().equals(actor.getTurnControlledBy())) engine.query(event);
        });
        return engine;
    }

    static mage.game.mulligan.Mulligan lobbyMulligan() {
        return OPENING_MULLIGAN==null ? new LondonMulligan(0) : new SearchLondonMulligan();
    }

    void lobbyCommand(JsonObject command) {
        String action=command.get("action").getAsString();
        JsonObject args=command.getAsJsonObject("args");
        if(action.equals("searchPolicyResult")) {policyBridge.complete(args);return;}
        String requestId=command.get("requestId").getAsString();
        try {
            if(action.equals("searchDecision")) {requestSearch(args,requestId);return;}
            if(action.equals("cardNameCatalog")) {
                emit(map("type","result","requestId",requestId,"ok",true,"data",map("names",CardRepository.instance.getNames())));
                return;
            }
            if(!action.startsWith("sendPlayer") || args.get("slot").getAsInt()!=0)
                throw new IllegalArgumentException("Invalid lobby bot command");
            respond(action,args);
            emit(map("type","result","requestId",requestId,"ok",true,"data",map()));
        } catch(RuntimeException failure) {emit(commandFailure(requestId,failure));}
    }

    void closeLobby(boolean finished) {
        try {
            var bot=game.getPlayer(players.get(0).getId());
            if(finished) emit(map("type","event","slot",0,"method","END_GAME_INFO","objectId",game.getId(),
                "data",map("gameView",view(bot.getId()),"clientPlayer",map("playerId",bot.getId()),
                           "won",bot.hasWon(),"lost",bot.hasLost(),"draw",bot.hasDrew())));
        } finally {
            closeOpponents();pending.clear();RichSearchFeatures.ENABLED.remove(game.getId());
            if(!finished) game.concede(players.get(0).getId());
        }
    }

    private Deck deck(JsonObject raw) throws Exception {
        if(raw.has("commanders") && raw.getAsJsonArray("commanders").size()>0)
            throw new IllegalArgumentException("Direct adapter currently supports constructed two-player decks, not Commander");
        DeckCardLists list=new DeckCardLists(); list.setName(raw.has("name")?raw.get("name").getAsString():"Direct deck");
        for(String zone:List.of("cards","sideboard")) {
            List<DeckCardInfo> cards=new ArrayList<>();
            for(JsonElement e:raw.has(zone)?raw.getAsJsonArray(zone):new JsonArray()) {
                JsonObject row=e.getAsJsonObject(); String name=row.get("cardName").getAsString();
                int amount=row.has("amount")?row.get("amount").getAsInt():1;
                if(amount<=0 || amount>2000) throw new IllegalArgumentException("Invalid card count");
                CardInfo info=row.has("setCode")?CardRepository.instance.findCardWithPreferredSetAndNumber(name,row.get("setCode").getAsString(),
                    row.has("cardNumber")?row.get("cardNumber").getAsString():null):CardRepository.instance.findCard(name,true);
                if(info==null) throw new IllegalArgumentException("Unknown card: "+name);
                cards.add(new DeckCardInfo(name,info.getCardNumber(),info.getSetCode(),amount));
            }
            if(zone.equals("cards")) list.setCards(cards); else list.setSideboard(cards);
        }
        Deck result=Deck.load(list,false,false);
        if(result.getCards().size()<60) throw new IllegalArgumentException("Constructed decks need at least 60 cards");
        return result;
    }
    @SuppressWarnings("unchecked") private List<Map<String,Object>> registeredLandProfile(Deck deck) {
        Map<String,Map<String,Object>> cards=new LinkedHashMap<>();
        for(Card card:deck.getCards()) {
            if(!card.getCardTypeForDeckbuilding().contains(CardType.LAND)) continue;
            Map<String,Object> profile=cards.get(card.getName());
            if(profile==null) {
                Map<String,Object> dto=(Map<String,Object>)ViewJson.of(new CardView(card));
                profile=map("name",card.getName(),"cardTypes",dto.get("cardTypes"),
                    "subTypes",dto.get("subTypes"),"rules",dto.get("rules"),"count",0);
                cards.put(card.getName(),profile);
            }
            profile.put("count",((Number)profile.get("count")).intValue()+1);
        }
        return new ArrayList<>(cards.values());
    }
    private Map<String,Object> view(UUID playerId) {
        var result=playerView(game,playerId);
        @SuppressWarnings("unchecked") var creatureState=(Map<String,Object>)result.get("engineState");
        creatureState.put("registeredCreatureTypes",registeredCreatureTypes.get(playerId));
        if(result.get("phase")==null) {
            @SuppressWarnings("unchecked") var state=(Map<String,Object>)result.get("engineState");
            state.put("registeredLandProfile",registeredLands.get(playerId));
        }
        return result;
    }
    static Map<String,Object> playerView(Game game,UUID playerId) {
        return playerView(game,playerId,true);
    }
    // Value-only inputs and non-playability menus do not consume this expensive
    // derived UI field. Exact rollback identities retain the complete view.
    static Map<String,Object> playerView(Game game,UUID playerId,boolean playability) {
        return playerView(game,playerId,playability,false);
    }
    static Map<String,Object> playerViewFrozen(Game game,UUID playerId,boolean playability) {
        return playerView(game,playerId,playability,true);
    }
    private static Map<String,Object> playerView(Game game,UUID playerId,boolean playability,boolean frozen) {
        // DTO construction and the explicit playable overlay are one read-only
        // operation, even outside waitForResponse (rollback boundaries). Never
        // retain these caches after returning to engine execution.
        Player priority=game.getPlayer(game.getPriorityPlayerId());
        Player actor=game.getPlayer(playerId);
        var query=actor instanceof ActionSearch.SimPlayer sim && sim.answeringQuery?sim:
            priority instanceof ActionSearch.SimPlayer sim?sim:null;
        boolean reusable=query!=null && query.answeringQuery;
        java.util.function.Supplier<Map<String,Object>> build=() -> {
            // A standalone view closes its own scope immediately: there is no
            // reuse to amortize a defensive copy of that one-shot DTO.
            if(!reusable) {
                var view=buildPlayerView(game,playerId,playability,false,frozen);
                return frozen?FrozenJson.freeze(view):view;
            }
            query.viewGame(game);
            var context=query.legalityContext();
            var key=new ActionSearch.SimPlayer.ViewKey(playerId,playability,context);
            var cached=query.queryViews.get(key);
            long generation=query.queryGeneration;
            if(cached==null) {
                var alternate=query.queryViews.get(new ActionSearch.SimPlayer.ViewKey(playerId,!playability,context));
                if(alternate==null) cached=buildPlayerView(game,playerId,playability,false,true);
                else {
                    // GameView's only mode-dependent field is the explicit
                    // playability overlay. Reuse the private base DTO in both
                    // directions without changing field order or observer data.
                    cached=new LinkedHashMap<>(alternate);
                    Object playable=playability && priority!=null && playerId.equals(priority.getTurnControlledBy())?
                        ActionSearch.profile("playerViewPlayability",() -> playableView(game,priority)):null;
                    cached.put("canPlayObjects",playable);ActionSearch.countPhase("playerViewOverlayReuses");
                }
                cached=FrozenJson.freeze(cached);
                if(generation==query.queryGeneration) query.queryViews.put(key,cached);
            } else ActionSearch.countPhase("playerViewCacheHits");
            // Consumers may attach overlays or edit nested DTOs. Cache only a
            // private detached value; never hand its mutable containers out.
            ActionSearch.countPhase(frozen?"playerViewFrozenReturns":"playerViewDetachedCopies");
            return frozen?cached:detachedView(cached);
        };
        return query==null?build.get():query.readOnlyQuery(build);
    }
    @SuppressWarnings("unchecked") static <T> T detachedView(T value) {
        if(value instanceof Map<?,?> map) {
            var copy=new LinkedHashMap<Object,Object>();
            map.forEach((key,item) -> copy.put(key,detachedView(item)));return (T)copy;
        }
        if(value instanceof List<?> list) {
            var copy=new ArrayList<Object>(list.size());
            for(var item:list) copy.add(detachedView(item));return (T)copy;
        }
        if(value instanceof Set<?> set) {
            var copy=new LinkedHashSet<Object>();
            for(var item:set) copy.add(detachedView(item));return (T)copy;
        }
        return value;
    }
    static Object playableView(Game game,Player player) {
        return player instanceof ActionSearch.SimPlayer sim?sim.playableView(game):
            ViewJson.of(player.getPlayableObjects(game,Zone.ALL));
    }
    /** A scoring-only horizon does not supply rollback identity or live menus. */
    static Map<String,Object> valueScoringView(Game game,UUID observer) {
        var player=game.getPlayer(observer);
        var priority=game.getPlayer(game.getPriorityPlayerId());
        var query=player instanceof ActionSearch.SimPlayer sim && sim.answeringQuery?sim:
            priority instanceof ActionSearch.SimPlayer sim?sim:null;
        // Retain the existing immutable cache when a read-only query already
        // owns a full view. Only standalone horizons bypass full serialization.
        if(query!=null && query.answeringQuery) return null;
        java.util.function.Supplier<Map<String,Object>> build=() -> buildPlayerView(game,observer,false,true,false);
        return query==null?build.get():query.readOnlyQuery(build);
    }
    @SuppressWarnings("unchecked") private static Map<String,Object> buildPlayerView(Game game,UUID playerId,
            boolean playability,boolean compact,boolean frozenChildren) {
        ActionSearch.countPhase("playerViewBuilds");
        boolean rich=RichSearchFeatures.ENABLED.contains(game.getId());
        GameView dto=ActionSearch.profile("playerViewConstruction",() -> new GameView(game.getState(),game,playerId,null));
        Player observer=game.getPlayer(playerId);
        Player priority=game.getPlayer(game.getPriorityPlayerId());
        Object playable=playability && priority!=null && priority.getTurnControlledBy().equals(playerId)?
            ActionSearch.profile("playerViewPlayability",() -> playableView(game,priority)):null;
        if(!compact) for(UUID controlled:observer.getPlayersUnderYourControl()) {
            Player player=game.getPlayer(controlled);
            dto.getOpponentHands().put(player.getName(),new SimpleCardsView(player.getHand().getCards(game),true));
        }
        Map<String,Object> result=ActionSearch.profile("playerViewSerialization",() ->
            (Map<String,Object>)(compact && !rich?ViewJson.compactValue(dto):
                frozenChildren?ViewJson.withFrozenChildren(dto):ViewJson.of(dto)));
        result.put("canPlayObjects",playable);
        Map<String,Object> visibleStack=(Map<String,Object>)result.get("stack");
        List<Map<String,Object>> stack=new ArrayList<>();
        for(StackObject object:game.getStack()) {
            Object raw=visibleStack.get(object.getId().toString());
            if(raw instanceof Map<?,?> && Boolean.FALSE.equals(((Map<?,?>)raw).get("faceDown"))) {
                var item=ability(game,object.getStackAbility());
                item.put("stackObjectId",object.getId());
                item.put("zoneChangeCounter",object.getZoneChangeCounter(game));
                stack.add(item);
            } else stack.add(map("stackObjectId",object.getId(),"detailsKnown",false));
        }
        Map<String,Object> engineState=map("schemaVersion",1,"observerId",playerId,"priorityPlayerId",game.getPriorityPlayerId(),
            "stack",stack,"provenance","engine");
        var turnHistory=observerTurnHistory(game,playerId);
        if(turnHistory!=null) engineState.put("observerTurnHistory",turnHistory);
        result.put("engineState",engineState);
        if(rich) result.put(RichSearchFeatures.KEY,RichSearchFeatures.capture(game,playerId,result,watchers(game)));
        return result;
    }
    private static mage.watchers.Watchers watchers(Game game) {
        try {return (mage.watchers.Watchers)WATCHERS.get(game.getState());}
        catch(IllegalAccessException ex) {throw new IllegalStateException("Cannot read XMage watcher map",ex);}
    }
    static Map<String,Object> observerTurnHistory(Game game,UUID observer) {
        // Avoid Watchers.get: XMage logs a stack trace for absent watchers.
        var watcher=(mage.watchers.common.RevoltWatcher)watchers(game).getOrDefault("RevoltWatcher",null);
        if(watcher==null) return null;
        return map("turnNumber",game.getTurnNum(),
            "permanentLeftBattlefieldUnderYourControl",watcher.revoltActive(observer));
    }
    private Map<String,Object> ability(Ability a) {return ability(game,a);}
    static Map<String,Object> ability(Game game,Ability a) {
        if(a==null) return null;
        String kind;
        switch(a.getAbilityType()) {
            case PLAY_LAND: kind="land_play"; break;
            case SPECIAL_ACTION: kind="special_action"; break;
            case SPECIAL_MANA_PAYMENT: kind="special_payment"; break;
            default: kind=a instanceof SpellAbility?"spell":a.isTriggeredAbility()?"triggered":a.isActivatedAbility()?"activated":"ability";
        }
        var costs=new ArrayList<Map<String,Object>>();
        for(Cost cost:a.getCosts()) costs.add(map("kind",cost.getClass().getSimpleName(),"text",cost.getText(),"paid",cost.isPaid()));
        var currentMode=a.getModes().getMode();
        // Mode selection clears the current mode before issuing its query.
        // Describe the alternatives without selecting a mode in the live game.
        var rules=currentMode==null
            ?a.getModes().values().stream().map(mode -> mode.getEffects().getTextStartingUpperCase(mode)).toList()
            :List.of(a.getEffects().getTextStartingUpperCase(currentMode));
        var source=a.getSourceObject(game);
        return map("id",a.getId(),"sourceId",a.getSourceId(),"controllerId",a.getControllerId(),"effectKind",kind,
            "abilityType",a.getAbilityType().name(),
            "name",source!=null?source.getName():"Ability",
            "rules",rules,
            "rule",a.getRule(),"cardTypes",List.of(),"provenance","engine",
            "activationCost",kind.equals("activated")?a.getCosts().getText():null,
            "cost",map("kind",kind.equals("spell")?"casting":kind.equals("activated")?"activation":
                kind.equals("special_action")?"special_action":kind.equals("special_payment")?"special_payment":"none",
                "mana",a.getManaCostsToPay().getText(),"components",costs),
            "targets",a.getTargets().stream().map(t -> map("zone",t.getZone(),"minimum",t.getMinNumberOfTargets(),
                "maximum",t.getMaxNumberOfTargets(),"selectedIds",t.getTargets())).toList());
    }
    private void query(PlayerQueryEvent event) {
        Player actor=game.getPlayer(event.getPlayerId());
        Player responder=game.getPlayer(actor.getTurnControlledBy());
        if(!(responder instanceof DecisionPlayer) || event.getQueryType()==PlayerQueryEvent.QueryType.PERSONAL_MESSAGE) return;
        int slot=players.entrySet().stream().filter(e -> e.getValue().getId().equals(responder.getId())).findFirst().orElseThrow().getKey();
        long rev=revision.incrementAndGet(); String id=UUID.randomUUID().toString();
        var context=DecisionPlayer.context();
        if(context!=null && !context.playerId().equals(actor.getId())) context=null;
        var options=event.getOptions();
        if(event.getQueryType()==PlayerQueryEvent.QueryType.SELECT && options!=null
                && options.get("possibleBlockers") instanceof Collection<?> blockers) {
            options=new HashMap<>(options);
            options.put("possibleBlockers",new ArrayList<>(BlockerOptions.selectable(game,actor.getId(),
                blockers.stream().map(UUID.class::cast).toList())));
        }
        Map<String,Object> data=map("gameView",view(responder.getId()),"message",event.getMessage(),
            "options",ViewJson.of(options),"required",event.isRequired(),"flag",event.isRequired(),
            "min",event.getMin(),"max",event.getMax());
        String method;
        switch(event.getQueryType()) {
            case ASK: method="GAME_ASK"; break;
            case SELECT: method="GAME_SELECT"; break;
            case PLAY_MANA: method="GAME_PLAY_MANA"; break;
            case PLAY_X_MANA: method="GAME_PLAY_XMANA"; break;
            case PICK_TARGET: method="GAME_TARGET"; break;
            case PICK_ABILITY: case CHOOSE_ABILITY: case CHOOSE_MODE: method="GAME_CHOOSE_ABILITY"; break;
            case CHOOSE_CHOICE: method="GAME_CHOOSE_CHOICE"; break;
            case CHOOSE_PILE: method="GAME_CHOOSE_PILE"; break;
            case AMOUNT: method="GAME_GET_AMOUNT"; break;
            case MULTI_AMOUNT: method="GAME_GET_MULTI_AMOUNT"; break;
            default: throw new IllegalArgumentException("Unsupported engine query: "+event.getQueryType());
        }
        CardsView cards=new CardsView();
        if(event.getCards()!=null) cards=new CardsView(game,event.getCards().getCards(game),actor.getId(),true);
        if(event.getPerms()!=null) for(var p:event.getPerms()) cards.put(p.getId(),new PermanentView(p,game.getCard(p.getId()),actor.getId(),game));
        if(event.getAbilities()!=null) {
            cards=new CardsView(event.getAbilities(),game);
            List<Map<String,Object>> abilities=event.getAbilities().stream().map(this::ability).toList();
            data.put("engineAbilities",abilities);
            if(method.equals("GAME_CHOOSE_ABILITY")) data.put("choices",ViewJson.of(new AbilityPickerView(
                new GameView(game.getState(),game,actor.getId(),null),null,event.getAbilities(),event.getMessage()).getChoices()));
        }
        if(event.getModes()!=null) data.put("choices",ViewJson.of(event.getModes()));
        data.put("cardsView1",ViewJson.of(cards)); data.put("targets",ViewJson.of(event.getTargets()));
        boolean naming=cardNaming(event);
        if(event.getChoice()!=null) {
            var choice=event.getChoice();
            var offered=choice.getChoices();
            var dto=map("keyChoices",choice.getKeyChoices(),"hintData",ViewJson.of(choice.getHintData()),
                "required",choice.isRequired());
            if(naming) dto.put("cardNaming",true);
            if(naming && offered.size()>4096 && offered.equals(CardRepository.instance.getNames()))
                dto.put("catalogSize",offered.size());
            else dto.put("choices",offered);
            data.put("choice",dto);
        }
        if(event.getPile1()!=null) data.put("cardsView1",ViewJson.of(new CardsView(game,event.getPile1(),actor.getId(),true)));
        if(event.getPile2()!=null) data.put("cardsView2",ViewJson.of(new CardsView(game,event.getPile2(),actor.getId(),true)));
        if(event.getMessages()!=null) data.put("messages",ViewJson.of(event.getMessages()));
        Map<String,Object> source=context!=null?ability(context.ability()):null;
        Map<String,Object> decision=map("schemaVersion",1,"id",id,"stateRevision",rev,"actorId",actor.getId(),
            "observerId",responder.getId(),
            "kind",event.getQueryType().name(),"purpose",context!=null?context.purpose():"engine_choice","source",source,
            "provenance","engine","visibility","player");
        if(actor.getId().equals(responder.getId()) && context!=null
                && event.getChoice() instanceof mage.choices.ChoiceCreatureType choice && choice.isRequired()) {
            var preferred=creatureManaType(game,actor,context.ability(),choice.getKeyChoices().keySet(),
                registeredCreatureTypes.get(actor.getId()));
            if(preferred!=null) decision.put("preferredManaCreatureType",preferred);
        }
        if(context!=null && context.target()!=null) {
            Target t=context.target();
            decision.put("selection",map("zone",t.getZone(),"minimum",t.getMinNumberOfTargets(),"maximum",t.getMaxNumberOfTargets(),
                "selectedIds",t.getTargets(),"required",t.isRequired(),"notTarget",t.isNotTarget(),
                "requirementsSatisfied",t.isChosen(game),
                "belongsToEffectTargets",context.ability()!=null?context.ability().getTargets().contains(t):null,
                "offeredIds",event.getTargets()!=null?event.getTargets():cards.keySet()));
        }
        if(context!=null && context.unpaid()!=null) decision.put("remainingPayment",map("text",context.unpaid().getUnpaid().getText(),
            "mana",ViewJson.of(context.unpaid().getUnpaid().getMana()),"paid",ViewJson.of(context.unpaid().getPayment())));
        if(context!=null && context.purpose().equals("mulligan")) {
            decision.put("mulligan",map("cardsIfKept",actor.getHand().size(),
                "cardsAfterMulligan",game.mulliganDownTo(actor.getId())));
            if(OPENING_MULLIGAN!=null) decision.put("openingMulligan",true);
        }
        var payment=DecisionPlayer.paymentContext(actor.getId());
        if(payment!=null) {
            decision.put("paymentRemaining",payment.unpaid().getUnpaid().getText());
            decision.put("paymentKind",payment.ability().getAbilityType().name());
        }
        Map<String,Object> paymentOptions=null;
        boolean poolOnly=false;
        List<String> paymentTypes=List.of();
        if(method.equals("GAME_PLAY_MANA") && context!=null && context.ability()!=null && context.unpaid()!=null
                && actor instanceof DecisionPlayer player) {
            var menu=player.paymentMenu(context.ability(),context.unpaid(),game);
            poolOnly=menu.poolOnly();
            paymentTypes=menu.types();
            paymentOptions=map("sourceIds",menu.sources(),"poolTypes",paymentTypes,"playerId",actor.getId(),"provenance","engine");
            decision.put("paymentOptions",paymentOptions);
        }
        data.put("engineDecision",decision);
        if(RichSearchFeatures.ENABLED.contains(game.getId())) {
            @SuppressWarnings("unchecked") var observerView=(Map<String,Object>)data.get("gameView");
            data.put("gameView",RichSearchFeatures.withQuery(game,observerView,event,context,data));
        }
        if(method.equals("GAME_TARGET")) {
            var offered=new LinkedHashSet<UUID>();
            if(event.getTargets()!=null) offered.addAll(event.getTargets());
            if(offered.isEmpty() && event.getOptions()!=null
                    && event.getOptions().get("possibleTargets") instanceof Collection<?> targets)
                for(var target:targets) offered.add((UUID)target);
            if(offered.isEmpty()) offered.addAll(cards.keySet());
            if(context!=null && context.target()!=null && event.getCards()!=null) {
                var target=context.target();
                UUID controller=target.getAffectedAbilityControllerId(actor.getId());
                offered.retainAll(target.possibleTargets(controller,context.ability(),game,new LinkedHashSet<>(offered)));
            }
            decision.put("legalTargetIds",offered);
        }
        if(source!=null) data.put("agentSource",source);
        if(actor.getId().equals(responder.getId()) && game instanceof SearchDuel duel)
            PlanHints.attach(duel.deckContext(actor.getId()),game,event,context,decision,data,null);
        if(actor.getId().equals(responder.getId())) {
            var castChoices=new ArrayList<ActionSearch.Answer>();
            if(method.equals("GAME_SELECT") && context!=null && context.purpose().equals("priority")
                    && data.get("gameView") instanceof Map<?,?> view
                    && view.get("canPlayObjects") instanceof Map<?,?> playable
                    && playable.get("objects") instanceof Map<?,?> objects) {
                for(var raw:objects.keySet()) {
                    var card=game.getCard(UUID.fromString(raw.toString()));
                    var permanent=game.getPermanent(UUID.fromString(raw.toString()));
                    if((card!=null && (actor.getHand().contains(card.getId()) || actor.getGraveyard().contains(card.getId()))
                            && !card.isLand(game)) || (permanent!=null && permanent.getAbilities(game).stream().anyMatch(ActionSearch::manaCostActivation)))
                        castChoices.add(new ActionSearch.Answer("sendPlayerUUID",raw.toString()));
                }
            } else if(ActionSearch.alternativeCostMenu(event) && !event.getChoice().isRequired()) {
                decision.put("alternativeCostMenu",true);
                for(var key:event.getChoice().getKeyChoices().keySet())
                    castChoices.add(new ActionSearch.Answer("sendPlayerString",key));
            }
            Map<String,Integer> castOutcomes=logCastProbes && !castChoices.isEmpty()?new LinkedHashMap<>():null;
            var blocked=ActionSearch.unpayableCasts(game,event,castChoices,castOutcomes);
            if(castOutcomes!=null) System.err.println(JSON.toJson(Map.of("type","cast_probe", "gameId",game.getId(),
                "prompt",method, "candidates",castChoices.size(), "outcomes",castOutcomes)));
            if(!blocked.isEmpty()) decision.put("unpayableCasts",blocked.stream().map(ActionSearch.Answer::dto).toList());
        }
        var searchRoot=ActionSearch.root();
        ActionSearch.rememberQuery(searchRoot,event);
        if(actionSearchNodes>0 && searchSlots.contains(slot) && actor.getId().equals(responder.getId())) {
            String key=ActionSearch.castPlanKey(event);
            if(key!=null) decision.put("castPlanKey",key);
            if(searchRoot!=null && ActionSearch.castPlanAbilityMenu(event)) {
                var bindings=new HashMap<String,Object>();
                searchRoot.liveTransportAbilities.getOrDefault(searchRoot.prefix.size(),Map.of()).forEach((lineage,answer) ->
                    bindings.put(ActionSearch.castPlanHash(lineage),answer.value()));
                if(!bindings.isEmpty()) {
                    decision.put("castPlanKey",ActionSearch.castPlanHash(ActionSearch.signature(event)));
                    decision.put("castPlanAbilities",bindings);
                }
            }
        }
        var proof=ActionSearch.PaymentProof.UNKNOWN;
        boolean searchable=!naming && actionSearchNodes>0 && searchSlots.contains(slot) && actor.getId().equals(responder.getId());
        if(actor.getId().equals(responder.getId()) && payment!=null) {
            var spell=payment.ability() instanceof SpellAbility?game.getStack().getSpell(payment.ability().getSourceId()):null;
            if(spell!=null && !spell.isResolving() || ActionSearch.manaCostActivation(payment.ability())) {
                List<Map<String,Object>> diagnostics=logCastProbes?new ArrayList<>():null;
                if(paymentOptions!=null && poolOnly) {
                    proof=new ActionSearch.PaymentProof(
                        PaymentOptions.verifiedPoolTypes(game,actor.getId(),payment.ability(),payment.unpaid(),paymentTypes,diagnostics)
                            .stream().map(type -> new ActionSearch.Answer("sendPlayerManaType",type)).toList(),List.of());
                    if(searchable) {
                        var next=ActionSearch.plannedPayment(searchRoot,event,Set.of(),paymentTypes);
                        if(next!=null && proof.verified().contains(next))
                            proof=new ActionSearch.PaymentProof(proof.verified(),proof.deadEnds(),next);
                    }
                } else if(switch(event.getQueryType()) {
                    case PLAY_MANA, ASK, PICK_TARGET, PICK_ABILITY, CHOOSE_ABILITY, CHOOSE_MODE, CHOOSE_CHOICE -> true;
                    default -> false;
                }) {
                    var choices=ActionSearch.menu(game,event);
                    if(paymentOptions!=null) choices=choices.stream().filter(a ->
                        !a.equals(new ActionSearch.Answer("sendPlayerBoolean",false))).toList();
                    proof=ActionSearch.paymentProof(game,event,choices,diagnostics,searchable);
                } else if(diagnostics!=null) diagnostics.add(Map.of("outcome","skipped_unsupported_prompt"));
                if(diagnostics!=null) {
                    var payingObject=spell!=null?spell:payment.ability().getSourceObject(game);
                    System.err.println(JSON.toJson(map("type","payment_probe","gameId",game.getId(),
                        "decisionId",id,"prompt",method,"spell",payingObject!=null?payingObject.getName():null,
                        "unpaid",payment.unpaid().getUnpaid().getText(),
                        "poolOnly",paymentOptions!=null && poolOnly,"verified",proof.verified().size(),"routes",diagnostics)));
                }
            }
        }
        List<ActionSearch.Answer> dominated=List.of();
        if(payment!=null && actor.getId().equals(responder.getId())) {
            try { dominated=ActionSearch.dominatedPayments(game,event,proof.verified()); }
            catch(ActionSearch.Cut | RuntimeException uncertain) { /* Leave unproven options available. */ }
        }
        if(!dominated.isEmpty()) decision.put("dominatedPaymentActions",dominated.stream().map(ActionSearch.Answer::dto).toList());
        if(!proof.verified().isEmpty()) decision.put("verifiedPaymentActions",proof.verified().stream().map(ActionSearch.Answer::dto).toList());
        if(!proof.deadEnds().isEmpty()) decision.put("deadEndPaymentActions",proof.deadEnds().stream().map(ActionSearch.Answer::dto).toList());
        if(paymentOptions!=null && poolOnly && paymentTypes.isEmpty() && actor.getId().equals(responder.getId()))
            ActionSearch.capturePaymentFailure(event,context.unpaid().getUnpaid().getText(),slot);
        if(searchable && proof.planned()!=null) decision.put("plannedPayment",proof.planned().dto());
        var gate=new CompletableFuture<SearchRequest>();
        if(searchable && deferActionSearch) {
            searchRequests.put(id,gate);
            decision.put("actionSearch",map("deferred",true,"supported",false,"evaluatedNodes",0));
        } else if(searchable) decision.put("actionSearch",search(event,slot,id,paymentSearchActions(event,null,proof,dominated),actionSearchWorkers));
        pending.put(slot,new Pending(id,rev,event,responder,paymentOptions,ActionSearch.root()));
        emit(map("type","event","slot",slot,"method",method,"objectId",game.getId(),"data",data));
        if(searchable && deferActionSearch) {
            try {
                SearchRequest request=gate.join();
                if(request!=null) {
                    var actions=paymentSearchActions(event,request.actions(),proof,dominated);
                    try {emit(map("type","result","requestId",request.requestId(),"ok",true,"data",search(event,slot,id,actions,request.workers())));}
                    catch(RuntimeException ex) {emit(commandFailure(request.requestId(),ex));}
                }
            } finally {searchRequests.remove(id);}
        }
    }
    private List<ActionSearch.Answer> paymentSearchActions(PlayerQueryEvent event,List<ActionSearch.Answer> actions,
                                                            ActionSearch.PaymentProof proof,List<ActionSearch.Answer> dominated) {
        // Deferred clients supply the actual offered menu, after observation and loop guards.
        if(actions!=null || proof.verified().isEmpty() && proof.deadEnds().isEmpty()) return actions;
        actions=ActionSearch.menu(game,event);
        var filtered=actions.stream().filter(a -> !proof.deadEnds().contains(a) && !dominated.contains(a)).toList();
        if(event.getQueryType()==PlayerQueryEvent.QueryType.PLAY_MANA) {
            var cancel=new ActionSearch.Answer("sendPlayerBoolean",false);
            var routes=filtered.stream().filter(a -> !a.equals(cancel)).toList();
            if(!routes.isEmpty() && proof.verified().containsAll(routes)) return routes;
        }
        return filtered.isEmpty()?actions:filtered;
    }
    private Map<String,Object> search(PlayerQueryEvent event,int slot,String id,List<ActionSearch.Answer> actions,int workers) {
        double[] model=playerSearchModels.get(slot);
        SearchModel.WEIGHTS.set(model==null?searchValueWeights:Arrays.copyOfRange(model,0,SearchModel.SIZE));
        SearchModel.PRIORS.set(model==null?searchPolicyWeights:Arrays.copyOfRange(model,SearchModel.SIZE,SearchModel.SIZE+SearchModel.ACTION_SIZE));
        SearchModel.RESIDUAL.set(model==null?searchResidualWeights:model.length==SearchModel.SIZE+SearchModel.ACTION_SIZE
            ?new double[SearchModel.RESIDUAL_SIZE]:Arrays.copyOfRange(model,SearchModel.SIZE+SearchModel.ACTION_SIZE,model.length));
        ReplayFailureCapture.SLOT.set(slot);
        try {
            SearchPolicyBridge.Stats stats=unifiedSearch?new SearchPolicyBridge.Stats():null;
            if(unifiedSearch) {
                var bridge=policyBridge;int buckets=valueVectorBuckets[slot];UUID observer=event.getPlayerId();
                SearchModel.POLICY.set((rows,deadline) -> bridge.evaluate(slot,rows,deadline,buckets,observer,stats));
            } else if(externalSearchLeaves) SearchModel.LEAVES.set((rows,deadline) -> leafBridge.evaluate(slot,rows,deadline));
            var context=DecisionPlayer.context();
            Map<String,Object> search;
            if(OPENING_MULLIGAN!=null && context!=null && context.purpose().equals("mulligan")) {
                search=map("supported",false,"reason","opening_mulligan","actorId",event.getPlayerId(),
                    "provenance","engine","openingMulligan",ActionSearch.openingMulligan(game,event,actionSearchMs,
                        actionSearchSamples,workers,OPENING_MULLIGAN));
            } else if(context!=null && context.purpose().equals("opening_bottom")) {
                search=map("supported",false,"reason","opening_bottom","actorId",event.getPlayerId(),"provenance","engine",
                    "openingBottom",ActionSearch.openingBottom(game,event,actions,actionSearchMs,workers));
            } else search=ActionSearch.search(game,event,actionSearchNodes,actionSearchDepth,actionSearchMs,actionSearchSamples,
                                              actionSearchMethod,actionSearchBatchSize,workers,actions);
            if(stats!=null) search.put("jvmPolicyCache",stats.snapshot());
            search.put("decisionId",id);return search;
        } finally {SearchModel.LEAVES.remove();SearchModel.POLICY.remove();ReplayFailureCapture.SLOT.remove();}
    }
    private Pending checkedPending(JsonObject args) {
        Pending p=pending.get(args.get("slot").getAsInt());
        if(p==null || !p.id().equals(args.get("decisionId").getAsString()) || p.revision()!=args.get("stateRevision").getAsLong()
           || !game.getId().toString().equals(args.get("gameId").getAsString()))
            throw new IllegalArgumentException("Stale or foreign decision");
        return p;
    }
    private void requestSearch(JsonObject args,String requestId) {
        Pending p=checkedPending(args);
        var gate=searchRequests.get(p.id());
        List<ActionSearch.Answer> actions=null;
        if(args.has("rootActions")) {
            var rows=args.getAsJsonArray("rootActions");
            if(rows.size()>64) throw new IllegalArgumentException("Too many root actions");
            actions=new ArrayList<>();
            for(var row:rows) {
                var entry=row.getAsJsonObject();var value=entry.get("value");Object answer;
                if(value.isJsonArray()) {
                    var amounts=new ArrayList<Integer>();
                    for(var n:value.getAsJsonArray()) amounts.add(n.getAsBigDecimal().intValueExact());
                    answer=List.copyOf(amounts);
                } else {
                    var primitive=value.getAsJsonPrimitive();
                    answer=primitive.isBoolean()?primitive.getAsBoolean():primitive.isNumber()?
                        primitive.getAsBigDecimal().intValueExact():primitive.getAsString();
                }
                actions.add(new ActionSearch.Answer(entry.get("action").getAsString(),answer));
            }
            actions=List.copyOf(actions);
        }
        int workers=args.has("searchWorkers") ? args.get("searchWorkers").getAsBigDecimal().intValueExact() : actionSearchWorkers;
        if(workers<actionSearchWorkers || workers>64) throw new IllegalArgumentException("Invalid deferred search worker count");
        if(gate==null || !gate.complete(new SearchRequest(requestId,actions,workers))) throw new IllegalArgumentException("Search already requested or unavailable");
    }

    private void respond(String action,JsonObject args) {
        int slot=args.get("slot").getAsInt(); Pending p=checkedPending(args);
        JsonElement value=args.get("value");
        validateAnswer(action,args,p);
        // Claim exactly once before waking the engine. A retry cannot answer a later query.
        if(!pending.remove(slot,p)) throw new IllegalArgumentException("Decision already answered");
        var gate=searchRequests.get(p.id());
        try {
            Object recordedValue=action.equals("sendPlayerManaType")?args.get("manaType").getAsString():
                value.getAsJsonPrimitive().isBoolean()?value.getAsBoolean():
                value.getAsJsonPrimitive().isNumber()?value.getAsInt():value.getAsString();
            ActionSearch.record(p.searchRoot(),p.event(),action,recordedValue);
            // Recording must finish before the game resumes query delivery.
            // HumanPlayer must then enter waitForResponse before its setter
            // can proceed, so release the gate before supplying the response.
            if(gate!=null) gate.complete(null);
            switch(action) {
                case "sendPlayerBoolean": p.player().setResponseBoolean(value.getAsBoolean()); break;
                case "sendPlayerUUID": p.player().setResponseUUID(UUID.fromString(value.getAsString())); break;
                case "sendPlayerString": p.player().setResponseString(value.getAsString()); break;
                case "sendPlayerInteger": p.player().setResponseInteger(value.getAsInt()); break;
                case "sendPlayerManaType":
                    p.player().setResponseManaType(p.event().getPlayerId(),ManaType.valueOf(args.get("manaType").getAsString())); break;
                default: throw new IllegalArgumentException("Unsupported response: "+action);
            }
        } catch(RuntimeException ex) { pending.putIfAbsent(slot,p); throw ex; }
    }
    static boolean cardNaming(PlayerQueryEvent event) {
        var choice=event.getChoice();
        return event.getQueryType()==PlayerQueryEvent.QueryType.CHOOSE_CHOICE && choice!=null
            && choice.getHintType()==mage.choices.ChoiceHintType.CARD && choice.getKeyChoices().isEmpty()
            && !choice.getChoices().isEmpty();
    }
    private void validateAnswer(String action,JsonObject args,Pending p) {
        Set<String> allowed;
        switch(p.event().getQueryType()) {
            case ASK: case PLAY_X_MANA: case CHOOSE_PILE: allowed=Set.of("sendPlayerBoolean"); break;
            case AMOUNT: allowed=Set.of("sendPlayerInteger"); break;
            case MULTI_AMOUNT: allowed=Set.of("sendPlayerString"); break;
            case CHOOSE_CHOICE: allowed=Set.of("sendPlayerString","sendPlayerBoolean"); break;
            case PICK_ABILITY: case CHOOSE_ABILITY: case CHOOSE_MODE: allowed=Set.of("sendPlayerUUID"); break;
            case PICK_TARGET: allowed=Set.of("sendPlayerUUID","sendPlayerBoolean"); break;
            case SELECT: allowed=Set.of("sendPlayerUUID","sendPlayerBoolean","sendPlayerString"); break;
            case PLAY_MANA: allowed=Set.of("sendPlayerUUID","sendPlayerBoolean","sendPlayerString","sendPlayerManaType"); break;
            default: throw new IllegalArgumentException("No answer accepted for query");
        }
        if(!allowed.contains(action)) throw new IllegalArgumentException("Response kind does not match query");
        if(action.equals("sendPlayerManaType")) {
            if(!p.event().getPlayerId().toString().equals(args.get("playerId").getAsString())) throw new IllegalArgumentException("Foreign mana pool");
            String type=args.get("manaType").getAsString();
            ManaType.valueOf(type);
            if(p.paymentOptions()!=null && !((Collection<?>)p.paymentOptions().get("poolTypes")).contains(type))
                throw new IllegalArgumentException("Mana selection cannot advance current payment");
            return;
        }
        JsonElement raw=args.get("value");
        if(raw==null || !raw.isJsonPrimitive()) throw new IllegalArgumentException("Primitive answer required");
        JsonPrimitive value=raw.getAsJsonPrimitive();
        if(action.equals("sendPlayerBoolean") && !value.isBoolean()) throw new IllegalArgumentException("Boolean required");
        if((action.equals("sendPlayerUUID") || action.equals("sendPlayerString")) && !value.isString())
            throw new IllegalArgumentException("String required");
        if(cardNaming(p.event())) {
            var choice=p.event().getChoice();
            if(action.equals("sendPlayerString") && !choice.getChoices().contains(value.getAsString())
                    || action.equals("sendPlayerBoolean") && (value.getAsBoolean() || choice.isRequired()))
                throw new IllegalArgumentException("Name is not offered for this decision");
        }
        if(action.equals("sendPlayerUUID")) {
            UUID id=UUID.fromString(value.getAsString());
            if(p.paymentOptions()!=null && !((Collection<?>)p.paymentOptions().get("sourceIds")).contains(id))
                throw new IllegalArgumentException("Source has no usable mana ability for current payment");
        }
        if(action.equals("sendPlayerInteger")) {
            if(!value.isNumber() || !value.getAsString().matches("-?\\d+")) throw new IllegalArgumentException("Integer required");
            long amount=value.getAsLong();
            if(amount<p.event().getMin() || amount>p.event().getMax()) throw new IllegalArgumentException("Amount outside query bounds");
        }
    }
}
