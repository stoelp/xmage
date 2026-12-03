package mtg.ai;

import java.lang.reflect.Field;
import java.util.*;
import mage.cards.*;
import mage.constants.Zone;
import mage.game.*;
import mage.game.events.*;

/** Observer knowledge, separate from the true hidden hand/library partition. */
final class SearchKnowledge implements java.io.Serializable {
    private static final long serialVersionUID=1L;
    // XMage exposes only a mutating getLookedAt(observer). Read the
    // pinned map directly instead of deep-copying every player/permanent just
    // to test for an observer entry. Never expose another observer's entries.
    private static final Field LOOKED_AT=lookedAtField();
    private static Field lookedAtField() {
        try {
            Field field=GameState.class.getDeclaredField("lookedAt");
            if(!Map.class.isAssignableFrom(field.getType())) throw new IllegalStateException("Unsupported looked-at map");
            field.setAccessible(true);return field;
        } catch(ReflectiveOperationException ex) {throw new IllegalStateException("Expected XMage looked-at map",ex);}
    }
    @SuppressWarnings("unchecked")
    private static LookedAt lookedAt(GameState state,UUID observer) {
        try {return ((Map<UUID,LookedAt>)LOOKED_AT.get(state)).get(observer);}
        catch(IllegalAccessException ex) {throw new IllegalStateException("Cannot read XMage looked-at map",ex);}
    }
    // Only explicit, observer-chosen top order is retained across prompts.
    final Map<UUID,Map<UUID,List<UUID>>> tops=new LinkedHashMap<>();
    SearchKnowledge() {}
    SearchKnowledge(SearchKnowledge source) {
        source.tops.forEach((observer,owners) -> {
            var copy=new LinkedHashMap<UUID,List<UUID>>();
            owners.forEach((owner,ids) -> copy.put(owner,new ArrayList<>(ids)));tops.put(observer,copy);
        });
    }
    static Set<UUID> visible(Game g,UUID observer) {
        Set<UUID> ids=new LinkedHashSet<>(g.getPlayer(observer).getHand());
        g.getState().getRevealed().values().forEach(ids::addAll);
        var looked=lookedAt(g.getState(),observer);
        if(looked!=null) looked.values().forEach(ids::addAll);
        for(var player:g.getPlayers().values()) ids.addAll(player.getGraveyard());
        for(var p:g.getBattlefield().getAllPermanents()) if(!p.isFaceDown(g)) ids.add(p.getId());
        g.getExile().getAllCards(g).stream().filter(card -> !card.isFaceDown(g)).forEach(card -> ids.add(card.getId()));
        return ids;
    }
    void rememberTop(Game g,UUID observer,Cards moved,Set<UUID> seen,boolean ordered) {
        if(!ordered && moved.size()!=1) return; // XMage randomizes unordered multi-card returns.
        var owners=tops.computeIfAbsent(observer,k -> new LinkedHashMap<>());
        for(var player:g.getPlayers().values()) {
            List<UUID> prefix=new ArrayList<>();
            for(UUID id:player.getLibrary().getCardList()) {
                if(!moved.contains(id) || !seen.contains(id)) break;
                prefix.add(id);
            }
            if(!prefix.isEmpty()) owners.put(player.getId(),prefix);
        }
    }
    void observe(Game g,GameEvent event) {
        if(event.getType()==GameEvent.EventType.LIBRARY_SHUFFLED || event.getType()==GameEvent.EventType.SHUFFLE_LIBRARY) {
            UUID owner=event.getTargetId();
            if(!g.getPlayers().containsKey(owner)) owner=event.getPlayerId();
            for(var known:tops.values()) known.remove(owner);
        }
    }
    void zoneChanged(Game g,UUID id,Zone from,Zone to) {
        if(tops.isEmpty() || from!=Zone.LIBRARY && to!=Zone.LIBRARY) return;
        var card=g.getCard(id);
        if(card==null) {tops.clear();return;}
        UUID owner=card.getOwnerId();
        for(var known:tops.values()) {
            if(to==Zone.LIBRARY) known.remove(owner); // unknown insertions can bury a known top
            else if(known.containsKey(owner)) known.get(owner).remove(id);
        }
    }
    static final class Constraints implements java.io.Serializable {
        private static final long serialVersionUID=1L;
        final Map<UUID,Set<UUID>> hands=new LinkedHashMap<>(),libraries=new LinkedHashMap<>();
        final Map<UUID,List<UUID>> top=new LinkedHashMap<>();
        int knownCards() {return hands.values().stream().mapToInt(Set::size).sum()+libraries.values().stream().mapToInt(Set::size).sum();}
    }
    static Constraints capture(Game g,UUID observer,PlayerQueryEvent event) {
        Constraints c=new Constraints();Set<UUID> seen=visible(g,observer);
        // The engine explicitly exposes these cards to the querying player.
        if(event!=null && observer.equals(event.getPlayerId()) && event.getCards()!=null) seen.addAll(event.getCards());
        Map<UUID,List<UUID>> history=g instanceof SearchDuel duel?duel.knowledge.tops.getOrDefault(observer,Map.of()):Map.of();
        for(var player:g.getPlayers().values()) {
            UUID owner=player.getId();Set<UUID> hand=new LinkedHashSet<>(),library=new LinkedHashSet<>();
            // XMage getCardList() allocates a detached list on every call.
            // Reuse one snapshot for membership and ordered-top validation.
            List<UUID> order=player.getLibrary().getCardList();
            for(UUID id:seen) {
                if(player.getHand().contains(id)) hand.add(id);
                if(order.contains(id)) library.add(id);
            }
            List<UUID> top=new ArrayList<>(history.getOrDefault(owner,List.of()));
            if(!order.subList(0,Math.min(top.size(),order.size())).equals(top))
                throw new ActionSearch.Cut("stale_observer_knowledge");
            if(player.isTopCardRevealed() && player.getLibrary().hasCards()) {
                UUID publicTop=player.getLibrary().getFromTop(g).getId();
                if(top.isEmpty()) top.add(publicTop);
                else if(!top.get(0).equals(publicTop)) throw new ActionSearch.Cut("conflicting_observer_knowledge");
            }
            library.addAll(top);c.hands.put(owner,hand);c.libraries.put(owner,library);c.top.put(owner,top);
        }
        return c;
    }
    private static void putSampledLibraryCard(Game game,UUID owner,UUID id) {
        if(game instanceof SearchDuel duel) duel.putSampledLibraryCard(owner,id);
        else game.getPlayer(owner).getLibrary().putOnBottom(game.getCard(id),game);
    }
    static void sample(Game g,UUID observer,long seed,Constraints c) {
        Random random=new Random(seed);
        for(var p:g.getPlayers().values()) {
            UUID owner=p.getId();Set<UUID> fixedHand=c.hands.getOrDefault(owner,Set.of());
            Set<UUID> fixedLibrary=c.libraries.getOrDefault(owner,Set.of());List<UUID> top=c.top.getOrDefault(owner,List.of());
            List<UUID> pool=p.getLibrary().getCardList();int hand=p.getHand().size();
            boolean opponent=!owner.equals(observer);
            if(!opponent && !new LinkedHashSet<>(p.getHand()).equals(fixedHand))
                throw new ActionSearch.Cut("observed_hand_replay_mismatch");
            if(opponent) pool.addAll(p.getHand());
            if(!pool.containsAll(fixedLibrary) || opponent && (!pool.containsAll(fixedHand) || fixedHand.size()>hand))
                throw new ActionSearch.Cut("knowledge_replay_mismatch");
            pool.removeAll(fixedLibrary);if(opponent) pool.removeAll(fixedHand);
            pool.sort(Comparator.comparing(UUID::toString));Collections.shuffle(pool,random);
            if(opponent) {
                int unknown=hand-fixedHand.size();
                if(pool.size()<unknown) throw new ActionSearch.Cut("knowledge_pool_too_small");
                p.getHand().clear();p.getHand().addAll(fixedHand);
                for(int i=0;i<unknown;i++) p.getHand().add(pool.remove(pool.size()-1));
                for(UUID id:p.getHand()) g.getState().setZone(id,Zone.HAND);
            }
            // Revealed library cards stay in the library without inventing
            // their position. Only explicitly known top order fixes positions.
            for(UUID id:fixedLibrary) if(!top.contains(id)) pool.add(id);
            Collections.shuffle(pool,random);
            p.getLibrary().clear();
            for(UUID id:top) putSampledLibraryCard(g,owner,id);
            for(UUID id:pool) putSampledLibraryCard(g,owner,id);
        }
    }
}
