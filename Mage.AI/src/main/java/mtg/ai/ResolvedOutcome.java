package mtg.ai;

import java.util.*;
import java.util.stream.Collectors;
import mage.game.Game;
import mage.view.PermanentView;

/** Conservative resource comparison on settled leaves from the same sampled world. */
record ResolvedOutcome(Object context, Side own, Side foe, Integer terminal) {
    static final int MAX_ACTIONS=8, MAX_OUTCOMES_PER_WORLD=4;
    record Side(int life,Set<UUID> hand,Map<UUID,Object> board) {
        boolean contains(Side other) {
            return life>=other.life && hand.containsAll(other.hand)
                && board.entrySet().containsAll(other.board.entrySet());
        }
    }

    static ResolvedOutcome terminal(int score) {return new ResolvedOutcome(null,null,null,score);}

    static ResolvedOutcome capture(Game game,UUID actor) {
        var state=game.getState();var effects=game.getContinuousEffects();
        // Do not compare a frontier with a resolved position, or guess the
        // value of pending effects, floating mana, or temporary board changes.
        if(game.getBattlefield().getAllPermanents().size()>8 || !game.getStack().isEmpty() || state.hasSimultaneousEvents() || !state.getDelayed().isEmpty()
                || !state.getTurnMods().isEmpty() || game.getTurn().isEndTurnRequested()
                || !effects.getLayeredEffects(game).isEmpty() || !effects.getRestrictionEffects().isEmpty()
                || game.getPlayers().values().stream().anyMatch(p -> !p.getManaPool().isEmpty()
                    || !state.getTriggered(p.getId()).isEmpty())
                || !game.getCombat().getGroups().isEmpty()) return null;
        var own=game.getPlayer(actor);
        var foe=game.getPlayers().values().stream().filter(p -> !p.getId().equals(actor)).findFirst().orElseThrow();
        var ownBoard=new HashMap<UUID,Object>();var foeBoard=new HashMap<UUID,Object>();
        for(var permanent:game.getBattlefield().getAllPermanents()) {
            if(permanent.isFaceDown(game) || !permanent.isPhasedIn() || !permanent.getAttachments().isEmpty()) return null;
            var view=ViewJson.of(new PermanentView(permanent,game.getCard(permanent.getId()),actor,game));
            (actor.equals(permanent.getControllerId())?ownBoard:foeBoard).put(permanent.getId(),view);
        }
        // Known resource changes in these other zones can be trade-offs. The
        // sampled hand/library IDs are only internal equality/containment keys.
        var context=Arrays.asList(game.getTurnNum(),game.getActivePlayerId(),game.getPriorityPlayerId(),game.getTurnStepType(),
            sideContext(own),sideContext(foe),game.getMonarchId(),game.getInitiativeId(),
            state.getCommand().stream().map(c -> c.getId()).collect(Collectors.toSet()),
            game.getExile().getAllCards(game).stream().map(c -> c.getId()).collect(Collectors.toSet()),
            effects.getReplacementEffects().stream().map(e -> List.of(e.getId(),e.isUsed())).collect(Collectors.toSet()));
        return new ResolvedOutcome(context,new Side(own.getLife(),Set.copyOf(own.getHand()),ownBoard),
            new Side(foe.getLife(),Set.copyOf(foe.getHand()),foeBoard),null);
    }

    private static Object sideContext(mage.players.Player p) {
        return Arrays.asList(List.copyOf(p.getLibrary().getCardList()),Set.copyOf(p.getGraveyard()),
            ViewJson.of(p.getCountersAsCopy()),p.getLandsPlayed());
    }

    // Returns -1 for worse or incomparable, 0 for equal, 1 for strictly better.
    int comparison(ResolvedOutcome other) {
        if(terminal!=null || other.terminal!=null)
            return terminal==null || other.terminal==null?-1:Integer.compare(terminal,other.terminal);
        if(!context.equals(other.context) || !own.contains(other.own) || !other.foe.contains(foe)) return -1;
        return own.equals(other.own) && foe.equals(other.foe)?0:1;
    }

    static final class Evidence {
        final List<Set<ResolvedOutcome>> worlds;
        boolean overflow;
        Evidence(int samples) {
            worlds=new ArrayList<>(samples);
            for(int i=0;i<samples;i++) worlds.add(new HashSet<>());
        }
        void add(int world,ResolvedOutcome state) {
            if(overflow) return;
            var distinct=worlds.get(world);
            if(state==null || distinct.add(state) && distinct.size()>MAX_OUTCOMES_PER_WORLD) {
                overflow=true;worlds.clear();
            }
        }
        boolean dominates(Evidence other) {
            if(overflow || other.overflow || worlds.size()!=other.worlds.size() || worlds.size()<2) return false;
            boolean strictlyBetter=false;
            for(int i=0;i<worlds.size();i++) {
                var mine=worlds.get(i);var theirs=other.worlds.get(i);
                if(mine.isEmpty() || theirs.isEmpty()) return false;
                for(var better:mine) for(var worse:theirs) {
                    int comparison=better.comparison(worse);
                    if(comparison<0) return false;
                    strictlyBetter|=comparison>0;
                }
            }
            return strictlyBetter;
        }
    }
}
