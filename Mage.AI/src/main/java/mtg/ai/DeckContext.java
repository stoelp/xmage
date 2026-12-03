package mtg.ai;

import com.google.gson.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Configured own-deck annotations, shared immutably by all replay snapshots. */
final class DeckContext implements java.io.Serializable {
    private static final long serialVersionUID=1L;
    static final String KEY="ownDeckContext";
    final List<String> state;
    final Map<String,List<String>> roles;
    final PlanHints hints;
    private final Map<Integer,int[]> stateIds=new ConcurrentHashMap<>();

    private DeckContext(List<String> state,Map<String,List<String>> roles,PlanHints hints) {
        this.state=List.copyOf(state);this.roles=Map.copyOf(roles);this.hints=hints;
    }
    private static List<String> strings(JsonArray raw,int limit) {
        if(raw==null || raw.size()>limit) throw new IllegalArgumentException("Invalid own-deck feature array");
        var out=new ArrayList<String>(raw.size());
        for(var value:raw) {
            if(!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString() || value.getAsString().length()>250)
                throw new IllegalArgumentException("Invalid own-deck feature token");
            out.add(value.getAsString());
        }
        return out;
    }
    static DeckContext parse(JsonObject raw) {
        if(!raw.has("schema") || !"1".equals(raw.get("schema").toString()))
            throw new IllegalArgumentException("Unsupported own-deck feature schema");
        var roles=new HashMap<String,List<String>>();
        var map=raw.getAsJsonObject("roles");
        if(map==null || map.size()>2000) throw new IllegalArgumentException("Invalid own-deck role map");
        // Up to 16 plan lines, each with 6 roles, 10 actions and targets, and 6 constraint kinds.
        map.entrySet().forEach(entry -> roles.put(entry.getKey(),strings(entry.getValue().getAsJsonArray(),512)));
        return new DeckContext(strings(raw.getAsJsonArray("state"),4096),roles,PlanHints.compile(raw.get(PlanHints.KEY)));
    }
    int[] stateIds(int buckets) {
        return stateIds.computeIfAbsent(buckets,n -> state.stream()
            .mapToInt(token -> 1+Math.floorMod(31*"deck.v1".hashCode()+token.hashCode(),n-1)).toArray());
    }
    static void attach(Map<String,Object> row,mage.game.Game game,UUID observer) {
        var run=ActionSearch.currentRun();
        // An opponent's registered list is not evidence in a root player's search.
        if((run==null || run.observer.equals(observer)) && game instanceof SearchDuel duel) {
            var context=duel.deckContext(observer);
            if(context!=null) row.put(KEY,context);
        }
    }
}
