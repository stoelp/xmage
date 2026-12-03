package mtg.ai;

import java.util.*;

/** Wire-only projection of already observer-filtered value horizons. Policy menus use the full DTO. */
final class CompactSearchView {
    // Keep these in sync with compact_game and CARD_FIELDS. Do not project
    // combat or engineState: their nested fields can enter checkpoint features.
    static final boolean ENABLED=!"0".equals(System.getenv("MTG_AI_COMPACT_SEARCH_VALUES"));
    static final Set<String> GAME=Set.of("turn","phase","step","activePlayerId","activePlayerName",
        "priorityPlayerName","combat","canPlayObjects","special","engineState",RichSearchFeatures.KEY);
    static final Set<String> PLAYER=Set.of("playerId","name","controlled","life","counters","manaPool",
        "handCount","libraryCount","hasLeft","isActive","hasPriority","passedTurn","passedUntilEndOfTurn",
        "passedUntilNextMain","passedAllTurns");
    static final Set<String> CARD=Set.of("id","name","displayName","rules","manaCostLeftStr","manaValue",
        "cardTypes","subTypes","superTypes","power","toughness","loyalty","counters","tapped","summoningSickness",
        "attacking","blocking","controllerId","faceDown","zone","playableStats","cardIcons","damage","controlled",
        "controllerName","phasedIn","attachments","color");
    static final List<String> PLAYER_ZONES=List.of("battlefield","graveyard","exile","commandList");
    static final List<String> GAME_ZONES=List.of("myHand","stack","myHelperEmblems");
    static final List<String> GROUPED_ZONES=List.of("exiles","revealed","lookedAt","companion");

    private static Map<String,Object> fields(Map<?,?> original,Set<String> keys) {
        var result=new LinkedHashMap<String,Object>();
        original.forEach((key,value) -> {if(keys.contains(key)) result.put((String)key,value);});
        return result;
    }

    static List<Map<String,Object>> cards(Object original) {
        var result=new ArrayList<Map<String,Object>>();
        if(original instanceof Map<?,?> map) map.forEach((key,value) -> {
            if(value instanceof Map<?,?> card) {
                var retained=fields(card,CARD);
                if(!retained.containsKey("id")) retained.put("id",key);
                result.add(retained);
            }
        });
        else if(original instanceof List<?> list) for(Object value:list) if(value instanceof Map<?,?> card)
            result.add(fields(card,CARD));
        return result;
    }

    static Map<String,Object> observation(Map<String,Object> row) {
        if(Boolean.TRUE.equals(row.get("compactGame")) || !"value".equals(row.get("kind"))
                || !(row.get("game") instanceof Map<?,?> game)) return row;
        var result=new LinkedHashMap<>(row);
        result.put("game",game(game));
        result.put("compactGame",true);
        return result;
    }

    static Map<String,Object> game(Map<?,?> game) {
        var view=fields(game,GAME);
        for(String zone:GAME_ZONES) view.put(zone,cards(game.get(zone)));
        var players=new ArrayList<Map<String,Object>>();
        if(game.get("players") instanceof List<?> list) for(Object item:list) if(item instanceof Map<?,?> player) {
            var summary=fields(player,PLAYER);
            for(String zone:PLAYER_ZONES) if(player.containsKey(zone)) summary.put(zone,cards(player.get(zone)));
            players.add(summary);
        }
        view.put("players",players);
        for(String zone:GROUPED_ZONES) {
            var groups=new ArrayList<Map<String,Object>>();
            if(game.get(zone) instanceof List<?> list) for(Object item:list) if(item instanceof Map<?,?> group)
                groups.add(EngineMain.map("name",group.get("name"),"cards",cards(group.get("cards"))));
            view.put(zone,groups);
        }
        return view;
    }
}
