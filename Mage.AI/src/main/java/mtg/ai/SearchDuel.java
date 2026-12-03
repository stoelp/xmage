package mtg.ai;

import mage.constants.*;
import mage.game.*;
import mage.game.mulligan.Mulligan;
import mage.game.events.GameEvent;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.UUID;

/** Capture complete replayable engine operations, including pending resolutions. */
final class SearchDuel extends TwoPlayerDuel {
    private static final long serialVersionUID=1L;
    private static final boolean DEFER_LEGALITY_HISTORY=!"0".equals(System.getenv("MTG_AI_SEARCH_DEFER_LEGALITY_HISTORY"));
    // Pinned GameState deep-copies these private maps via CardUtil, which
    // preserves their Copyable contract on descendant legality snapshots.
    private static final java.lang.reflect.Field CARD_STATES=stateMapField("cardState");
    private static final java.lang.reflect.Field VALUES=stateMapField("values");
    private static final java.lang.reflect.Field OBJECT_ATTRIBUTES=stateMapField("mageObjectAttribute");
    private static java.lang.reflect.Field stateMapField(String name) {
        try {
            var field=GameState.class.getDeclaredField(name);
            return field.getType()==java.util.Map.class && field.trySetAccessible()?field:null;
        } catch(ReflectiveOperationException | RuntimeException unavailable) {return null;}
    }
    @SuppressWarnings("unchecked") private void deferStateMap(java.lang.reflect.Field field) {
        if(field==null) return;
        try {
            var map=(java.util.Map<Object,Object>)field.get(state);
            if(!map.isEmpty() && !(map instanceof DeferredCopyMap)) field.set(state,new DeferredCopyMap<>(map));
        } catch(IllegalAccessException unavailable) { /* Keep XMage's ordinary deep copy. */ }
    }
    final SearchKnowledge knowledge;
    Long evaluationSeed;
    private java.util.Map<java.util.UUID,DeckContext> ownDeckContexts=java.util.Map.of();
    void deckContexts(java.util.Map<java.util.UUID,DeckContext> contexts) {ownDeckContexts=java.util.Map.copyOf(contexts);}
    DeckContext deckContext(java.util.UUID player) {return ownDeckContexts.get(player);}
    private java.util.Map<java.util.UUID,Integer> evaluationSlots=java.util.Map.of();
    void evaluationSlots(java.util.Map<java.util.UUID,Integer> slots) {evaluationSlots=java.util.Map.copyOf(slots);}
    final java.util.Map<java.util.UUID,Integer> shuffleCounts=new java.util.LinkedHashMap<>();
    SearchDuel(MultiplayerAttackOption attack,RangeOfInfluence range,Mulligan mulligan,int deck,int life,int hand) {
        super(attack,range,mulligan,deck,life,hand);
        knowledge=new SearchKnowledge();
    }
    SearchDuel(SearchDuel source) {
        super(source);
        // XMage deliberately omits the transient priority iterator on copies.
        // Replay uses normal HumanPlayer rollback for cancelled payments.
        playerList=state.getPlayerList();
        knowledge=new SearchKnowledge(source.knowledge);
        ownDeckContexts=source.ownDeckContexts;
        evaluationSeed=source.evaluationSeed;evaluationSlots=source.evaluationSlots;shuffleCounts.putAll(source.shuffleCounts);
        // These histories are consulted only by specific triggers or zone
        // changes. After XMage detaches them, let untouched nested legality
        // forks share templates rather than deep-copying the values again.
        if(DEFER_LEGALITY_HISTORY) {
            lkiShortLiving=deferValues(lkiShortLiving);
            targetedMap=deferValues(targetedMap);
            enterWithCounters=deferValues(enterWithCounters);
        }
    }
    private static <K,V> java.util.Map<K,V> deferValues(java.util.Map<K,V> map) {
        return map.isEmpty() || map instanceof DeferredCopyMap?map:new DeferredCopyMap<>(map);
    }
    // Only the freshly detached root owns every card/state reference. Later
    // copies retain the copy-on-read contract, including nested legality games.
    void deferSnapshotCards() {
        state.enableCopyOnReadForSearch();
        if(!gameCards.isEmpty() && !(gameCards instanceof DeferredCardMap)) gameCards=new DeferredCardMap(gameCards);
        deferStateMap(CARD_STATES);
        if(DEFER_LEGALITY_HISTORY) {deferStateMap(VALUES);deferStateMap(OBJECT_ATTRIBUTES);}
        // Old zone/activation history is often untouched by legality probes.
        // Preserve complete LKI, but copy only values that actually escape.
        // Empty maps have nothing to defer; retaining their ordinary engine
        // copies avoids three wrapper/ownership allocations per simulation.
        if(!lki.isEmpty() && !(lki instanceof DeferredCopyMap)) lki=new DeferredCopyMap<>(lki);
        if(!lkiCardState.isEmpty() && !(lkiCardState instanceof DeferredCopyMap)) lkiCardState=new DeferredCopyMap<>(lkiCardState);
        if(!lkiExtended.isEmpty() && !(lkiExtended instanceof DeferredCopyMap)) lkiExtended=new DeferredCopyMap<>(lkiExtended);
    }
    void putSampledLibraryCard(java.util.UUID owner,java.util.UUID id) {
        var library=getPlayer(owner).getLibrary();
        if(gameCards instanceof DeferredCardMap cards && cards.putTemplateOnBottom(id,owner,library,this)) return;
        library.putOnBottom(getCard(id),this);
    }
    boolean addPossibleManaCards(java.util.Set<UUID> shadowed,java.util.Set<UUID> candidates) {
        if(!(gameCards instanceof DeferredCardMap cards)) return false;
        cards.addPossibleManaCards(this,shadowed,candidates);
        return true;
    }
    @Override public SearchDuel copy() {
        BoundedMctsPlayer.checkBudget();
        return new SearchDuel(this);
    }
    private void invalidateQueries() {
        ActionSearch.replayMutation(this);clearQueryCaches();
    }
    private void clearQueryCaches() {
        if(state==null) return;
        for(var player:state.getPlayers().values()) if(player instanceof ActionSearch.SimPlayer sim && sim.answeringQuery) {
            sim.clearQueryCache();ActionSearch.countPhase("queryMutationInvalidations");
        }
    }
    @Override public synchronized void applyEffects() {
        // Same immutable cast checkpoint permits only audited deterministic
        // normalization. Actual events/zone changes still break the witness.
        ActionSearch.replayPriorityMaintenance(this);clearQueryCaches();super.applyEffects();
    }
    @Override public Game createSimulationForPlayableCalc() {
        ActionSearch.countPhase("playableSimulationCopies");
        long started=System.nanoTime();
        try {return ActionSearch.profile("playableSimulationCopy",() -> super.createSimulationForPlayableCalc());}
        finally {
            var run=ActionSearch.currentRun();
            if(run!=null) {
                String reason=ActionSearch.COPY_REASON.get();if(reason==null) reason="other";
                run.legalityCopyCounts.merge(reason,1L,Long::sum);
                run.legalityCopyNanos.merge(reason,System.nanoTime()-started,Long::sum);
            }
        }
    }
    @Override public boolean checkIfGameIsOver() {
        BoundedMctsPlayer.checkBudget();
        return super.checkIfGameIsOver();
    }
    private transient mage.abilities.Ability resolvingAbility;
    mage.abilities.Ability resolvingAbility() {return resolvingAbility;}
    @Override public void playPriority(UUID activePlayerId,boolean resuming) {
        ActionSearch.priorityWindow(() -> super.playPriority(activePlayerId,resuming));
    }

    @Override protected void resolve() {
        ActionSearch.replayMutation(this);
        BoundedMctsPlayer.checkBudget();
        var previous=resolvingAbility;
        var top=getStack().peek();
        resolvingAbility=top instanceof mage.game.stack.Spell spell?spell.getSpellAbility():
            top instanceof mage.abilities.Ability ability?ability:null;
        try {
            ActionSearch.within(this,"resolution",new ReplayFailureCapture.Operation("resolution",null,null,null), () -> ActionSearch.profile("resolution",() -> { super.resolve(); return null; }));
        } finally {resolvingAbility=previous;}
    }
    private static final String LOOP_DRAW_PROMPT="Draw game because of infinite looping?";
    private static final class LoopCheck {
        final ArrayDeque<UUID> recentSources=new ArrayDeque<>(4);
        final HashMap<UUID,Integer> life=new HashMap<>();
        int turn, stackSize, consecutive;
        PhaseStep step;
        boolean enteredRoom;
    }
    // Like XMage's original guard, this is local to the current execution, not a game snapshot.
    private transient LoopCheck loopCheck;
    @Override protected void checkInfiniteLoop(UUID source) {
        if(loopCheck==null) loopCheck=new LoopCheck();
        var check=loopCheck;
        int turn=getTurnNum(), stackSize=getStack().size();
        var step=getTurnStepType();
        boolean newStep=turn!=check.turn || step!=check.step;
        if(newStep) check.recentSources.clear();
        boolean repeated=source!=null && check.recentSources.remove(source);
        if(source!=null) {
            if(check.recentSources.size()==4) check.recentSources.removeFirst();
            check.recentSources.addLast(source);
        }
        boolean lifeLost=false;
        for(var player:getPlayers().values()) {
            int life=player.getLife();
            var previous=check.life.put(player.getId(),life);
            if(previous!=null && life<previous) lifeLost=true;
        }
        check.consecutive=repeated && stackSize>=check.stackSize && !lifeLost && !check.enteredRoom?check.consecutive+1:0;
        check.turn=turn;check.step=step;check.stackSize=stackSize;check.enteredRoom=false;
        if(check.consecutive<16) return;

        check.consecutive=0;
        UUID controller=resolvingAbility==null?getControllerId(source):resolvingAbility.getControllerId();
        if(controller==null || getPlayer(controller)==null) return;
        var players=state.getPlayersInRange(controller,this);
        for(var id:players) {
            if(!getPlayer(id).chooseUse(Outcome.Detriment,LOOP_DRAW_PROMPT,null,this)) return;
        }
        String reason="Loop draw: 16 consecutive repeated resolutions without stack shrink, life loss, or dungeon progress"
            + " (turn " + turn + ", step " + step + ", source " + source + ")";
        informPlayers(reason);
        if(!isSimulation()) org.apache.log4j.Logger.getLogger(SearchDuel.class).warn(getId()+": "+reason);
        for(var id:players) getPlayer(id).drew(this);
    }
    @Override public boolean checkStateAndTriggered() {
        ActionSearch.replayPriorityMaintenance(this);
        BoundedMctsPlayer.checkBudget();
        ActionSearch.tick();
        boolean changed=ActionSearch.within(this,"state_and_triggers",new ReplayFailureCapture.Operation("state_and_triggers",null,null,null), () -> ActionSearch.profile("stateAndTriggers",() -> super.checkStateAndTriggered()));
        if(changed) ActionSearch.replayMutation(this);
        return changed;
    }
    void resolveOne() { resolve(); }
    void playOpening() {
        // The replay has kept the learner's hand. Assume the other player
        // keeps their sampled hand as well; never redo the opening draw.
        var options=getOptions();
        if(startingPlayerId==null || getTurnNum()!=1 || options.planeChase
                || !options.perPlayerEmblemCards.isEmpty() || !options.globalEmblemCards.isEmpty()
                || getPlayers().values().stream().anyMatch(p -> p.getHand().getCards(this).stream().anyMatch(
                    card -> card.getAbilities(this).stream().anyMatch(mage.abilities.OpeningHandAction.class::isInstance))))
            throw new ActionSearch.Cut("unsupported_opening_setup");
        state.setChoosingPlayerId(null);
        state.resetWatchers();
        initGameDefaultHelperEmblems();
        play(startingPlayerId);
    }
    @Override public void addEffect(mage.abilities.effects.ContinuousEffect effect,mage.abilities.Ability source) {
        super.addEffect(effect,source);
        if(effect.getClass()==mage.abilities.effects.common.PrepareCastFromExileEffect.class)
            ActionSearch.preparedCopy(this,source.getSourceId());
    }
    @Override public java.util.UUID addDelayedTriggeredAbility(mage.abilities.DelayedTriggeredAbility ability,mage.abilities.Ability source) {
        java.util.UUID id=super.addDelayedTriggeredAbility(ability,source);
        ActionSearch.delayedAbility(this,id,source);
        return id;
    }
    @Override public void addSimultaneousEvent(GameEvent event) {
        invalidateQueries();
        // Simultaneous events are later handled by GameState, bypassing
        // fireEvent. Observe creation now; do not dispatch it or its triggers.
        ActionSearch.createdToken(this,event);
        super.addSimultaneousEvent(event);
    }
    @Override public void fireEvent(GameEvent event) {
        if(event.getType()==GameEvent.EventType.ROOM_ENTERED && loopCheck!=null) loopCheck.enteredRoom=true;
        invalidateQueries();
        BoundedMctsPlayer.checkBudget();
        ActionSearch.turnEvent(this,event);
        ActionSearch.createdToken(this,event);
        if(event.getType()==GameEvent.EventType.LIBRARY_SHUFFLED) {
            var owner=getPlayers().containsKey(event.getTargetId())?event.getTargetId():event.getPlayerId();
            if(!ActionSearch.searchShuffle(this,owner) && evaluationSeed!=null && evaluationSlots.containsKey(owner)) {
                int count=shuffleCounts.merge(owner,1,Integer::sum);
                seededShuffle(this,owner,evaluationSeed+1000003L*evaluationSlots.get(owner)+104729L*count);
            }
            ActionSearch.observedShuffle(this,owner);
        }
        if(knowledge!=null) knowledge.observe(this,event);
        super.fireEvent(event);
    }
    static void seededShuffle(Game game,java.util.UUID owner,long seed) {
        var library=game.getPlayer(owner).getLibrary();
        var ids=new java.util.ArrayList<>(library.getCardList());
        ids.sort(java.util.Comparator.comparing((java.util.UUID id) -> game.getCard(id).getName())
            .thenComparing(java.util.UUID::toString));
        java.util.Collections.shuffle(ids,new java.util.Random(seed));
        library.clear();for(var id:ids) library.putOnBottom(game.getCard(id),game);
    }
    @Override public void setZone(java.util.UUID id,Zone zone) {
        invalidateQueries();
        if(knowledge!=null) knowledge.zoneChanged(this,id,state.getZone(id),zone);
        super.setZone(id,zone);
    }
    @Override public GameState restoreState(int bookmark,String context) {
        invalidateQueries();
        GameState restored=super.restoreState(bookmark,context);
        if(restored!=null) {
            loopCheck=null;
            if(knowledge!=null) knowledge.tops.clear();
        }
        return restored;
    }
}
