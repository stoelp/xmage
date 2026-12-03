package mtg.ai;

import mage.constants.PhaseStep;
import mage.constants.Zone;
import mage.game.Game;
import mage.game.events.PlayerQueryEvent;
import mage.game.turn.Step;

import java.util.*;

/** Immutable wire menus at replay roots and the first quiet priority query following a captured cast. */
final class ReplayPriorityMenus {
    private static final int LIMIT=64;
    private static final ActionSearch.Answer PASS=new ActionSearch.Answer("sendPlayerBoolean",false);
    private static final Map<String,PlayerQueryEvent.QueryType> PRIORITY_OPTIONS=Map.of("queryType",PlayerQueryEvent.QueryType.SELECT);
    record Key(Object bindings, UUID observer, UUID actor, long seed, int depth, SearchKnowledge.Constraints knowledge,
               String message, int turn, PhaseStep step, Step.StepPart part, UUID active, int stackSize) {}
    record CastPrefix(Object root, List<ActionSearch.Answer> trace) {}
    private record Source(UUID id, Zone zone, int incarnation) {}
    private record Menu(List<ActionSearch.Answer> answers, List<Source> sources) {}
    private final Map<Key,Menu> menus=new LinkedHashMap<>();

    static boolean standardPriority(Game game,PlayerQueryEvent event) {
        var context=DecisionPlayer.context();
        UUID actor=event.getPlayerId();
        if(!(game instanceof SearchDuel) || !actor.equals(game.getPriorityPlayerId())
                || event.getQueryType()!=PlayerQueryEvent.QueryType.SELECT || event.getAbilities()!=null
                || event.getOptions()!=null && !event.getOptions().isEmpty() && !PRIORITY_OPTIONS.equals(event.getOptions())
                || context==null || !context.playerId().equals(actor) || !context.purpose().equals("priority")
                || context.ability()!=null || context.target()!=null || context.unpaid()!=null
                || !(game.getPlayer(actor) instanceof ActionSearch.SimPlayer sim) || !sim.plainPlayableQuery()) return false;
        String message=event.getMessage();
        return "Play spells and abilities".equals(message) || "Play instants and activated abilities".equals(message);
    }

    static Key key(ActionSearch.Run run,Game game,PlayerQueryEvent event) {
        if(game!=run.replayGame || !run.root.kind.equals("priority") || !run.sampled || run.belief!=null
                || run.castProbe!=null || run.verifyCast || SearchModel.PROOF_ONLY.get()) return null;
        var checkpoint=run.priorityCheckpoint;
        boolean continuation=checkpoint!=null && run.queries==run.checkpointEntryQuery+1;
        if(!continuation && (run.cursor!=0 || !run.root.prefix.isEmpty() || !run.rejectionCacheSafe
                || !run.observer.equals(event.getPlayerId()))) return null;
        if(!standardPriority(game,event)) return null;
        // A checkpoint is the identity of an immutable exact replay prefix.
        // Include seed and actor so no sampled hand is reused by a sibling.
        int depthScope=continuation || run.root.driver instanceof ReplayFailureCapture.Operation op
            && "priority".equals(op.kind()) && run.observer.equals(op.actor())?0:run.depth;
        return new Key(continuation?checkpoint.menuScope:run.root.bindingStamp,run.observer,event.getPlayerId(),run.seed,
            depthScope,run.knowledge,event.getMessage(),game.getTurnNum(),game.getTurnStepType(),
            game.getStep()==null?null:game.getStep().getStepPart(),game.getActivePlayerId(),game.getStack().size());
    }

    List<ActionSearch.Answer> lookup(Key key,Game game,ReplayIdentity identity,ActionSearch.Answer selected) {
        Menu menu;
        synchronized(this) {menu=menus.get(key);}
        if(menu==null || menu.answers.isEmpty() || selected!=null && !menu.answers.contains(selected)) return null;
        var state=game.getState();
        for(var source:menu.sources) {
            if(identity.generated(source.id) || state.getZone(source.id)!=source.zone
                    || state.getZoneChangeCounter(source.id)!=source.incarnation) return null;
        }
        if(selected!=null && !selected.equals(PASS) && game.getObject(UUID.fromString(selected.value().toString()))==null) return null;
        return menu.answers;
    }

    synchronized void invalidate(Key key) {
        if(menus.containsKey(key)) menus.put(key,new Menu(List.of(),List.of()));
    }

    void remember(Key key,Game game,ReplayIdentity identity,List<ActionSearch.Answer> answers) {
        if(!answers.contains(PASS)) {invalidate(key);return;}
        var state=game.getState();var sources=new ArrayList<Source>();
        for(var answer:answers) {
            if(answer.equals(PASS)) continue;
            if(!answer.action().equals("sendPlayerUUID")) {invalidate(key);return;}
            var id=UUID.fromString(answer.value().toString());
            Zone zone=state.getZone(id);
            // Exile, stack/command actions, and generated IDs can carry
            // permissions or bindings that must be discovered on this replay.
            if(identity.generated(id) || zone!=Zone.HAND && zone!=Zone.BATTLEFIELD) {invalidate(key);return;}
            sources.add(new Source(id,zone,state.getZoneChangeCounter(id)));
        }
        synchronized(this) {
            var entry=new Menu(List.copyOf(answers),List.copyOf(sources));
            var previous=menus.get(key);
            if(previous!=null && !previous.equals(entry)) {
                // If an independently regenerated menu diverges, do not
                // replace one witness by another for the same replay scope.
                menus.put(key,new Menu(List.of(),List.of()));
            } else if(previous==null) {
                menus.put(key,entry);
                if(menus.size()>LIMIT) menus.remove(menus.keySet().iterator().next());
            }
        }
    }
}
