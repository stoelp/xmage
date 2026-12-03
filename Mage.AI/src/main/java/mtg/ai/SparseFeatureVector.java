package mtg.ai;

import java.util.*;

/** Visible structural and rules-text features, plus optional own-deck plan hints. */
final class SparseFeatureVector {
    static final String HEAD="other";
    static String pack(List<int[]> rows) {return Base64.getEncoder().encodeToString(packBytes(rows));}
    static byte[] packBytes(List<int[]> rows) {
        byte[] packed=new byte[3*rows.stream().mapToInt(row -> row.length).sum()];
        int pos=0;
        for(int[] row:rows) for(int id:row) {
            packed[pos++]=(byte)id;packed[pos++]=(byte)(id>>>8);packed[pos++]=(byte)(id>>>16);
        }
        return packed;
    }
    private static final String[] GAME_FIELDS={"turn","phase","step"}, PLAYER_FIELDS={"life","handCount","libraryCount","isActive"},
        PLAYER_ZONES={"battlefield","graveyard","exile","commandList"}, TYPE_FIELDS={"cardTypes","subTypes","superTypes"},
        CARD_FIELDS={"name","manaValue","power","toughness","loyalty","tapped","damage","summoningSickness","attacking","blocking","faceDown"};
    private record Located(String zone,Map<?,?> card) {}
    private static final class Row {
        private int[] ids=new int[32];
        private int size;
        private final int buckets;
        Row(int buckets) {this.buckets=buckets;}
        void add(String field,Object value) {
            String text;
            if(value instanceof Enum<?> e) text=e.name();
            else if(value instanceof String || value instanceof Boolean || value instanceof Byte || value instanceof Short
                    || value instanceof Integer || value instanceof Long) text=value.toString();
            else return;
            addId(1+Math.floorMod(31*field.hashCode()+text.hashCode(),buckets-1));
        }
        void addId(int id) {
            if(size==ids.length) ids=Arrays.copyOf(ids,size*2);
            ids[size++]=id;
        }
        void extend(int[] values) {
            if(size+values.length>ids.length) ids=Arrays.copyOf(ids,Math.max(size+values.length,2*ids.length));
            System.arraycopy(values,0,ids,size,values.length);size+=values.length;
        }
        int[] finish() {return Arrays.copyOf(ids,size);}
    }
    private static List<?> list(Object value) {return value instanceof List<?> items?items:List.of();}
    private static void features(Row row,String zone,Map<?,?> card) {
        String prefix=zone+".";
        for(String field:CARD_FIELDS) {
            Object value=card.get(field);
            if(value!=null) row.add(prefix+field,value);
        }
        for(String field:TYPE_FIELDS) {
            var types=list(card.get(field));
            if(!types.isEmpty()) {
                String key=prefix+field;
                for(Object type:types) row.add(key,type);
            }
        }
    }
    private static void locate(Map<String,Located> index,Object id,String zone,Map<?,?> card) {
        if(index!=null && (id instanceof UUID || id instanceof String)) index.put(id.toString(),new Located(zone,card));
    }
    private static void roles(Row row,DeckContext context,String zone,Map<?,?> card) {
        if(context!=null && !zone.startsWith("opp.") && card.get("name") instanceof String name)
            for(String role:context.roles.getOrDefault(name,List.of())) row.add("deck.v1.role."+zone,role);
    }
    private static void card(Row state,Map<String,Located> index,String zone,Object key,Object entry,DeckContext context) {
        if(!(entry instanceof Map<?,?> card)) return;
        if(state!=null) {state.add("zone",zone);features(state,zone,card);roles(state,context,zone,card);}
        locate(index,card.containsKey("id")?card.get("id"):key,zone,card);
    }
    private static void cards(Row state,Map<String,Located> index,String zone,Object raw,DeckContext context) {
        if(raw instanceof Map<?,?> map) {
            if(state!=null) state.add(zone+".count",map.size());
            map.forEach((key,entry) -> card(state,index,zone,key,entry,context));
        } else {
            var items=list(raw);
            if(state!=null) state.add(zone+".count",items.size());
            for(Object entry:items) card(state,index,zone,null,entry,context);
        }
    }
    static List<int[]> rows(Map<String,Object> observation,int buckets) {
        var game=(Map<?,?>)observation.get("game");var prompt=(Map<?,?>)observation.get("prompt");
        var answers=list(observation.get("answers"));
        var context=observation.get(DeckContext.KEY) instanceof DeckContext c?c:null;
        var state=new Row(buckets);var rows=new ArrayList<int[]>(1+answers.size());
        if(context!=null) state.extend(context.stateIds(buckets));
        Map<String,Located> index=answers.isEmpty()?null:new HashMap<>();
        for(String field:GAME_FIELDS) state.add(field,game.get(field));
        state.add("method",prompt.get("method"));
        cards(state,index,"myHand",game.get("myHand"),context);cards(state,index,"stack",game.get("stack"),context);
        for(Object entry:list(game.get("players"))) if(entry instanceof Map<?,?> player) {
            String side=Boolean.TRUE.equals(player.get("controlled"))?"own.":"opp.";
            for(String field:PLAYER_FIELDS) state.add(side+field,player.get(field));
            for(String zone:PLAYER_ZONES) cards(state,index,side+zone,player.get(zone),context);
            locate(index,player.get("playerId"),side+"player",null);
        }
        var rich=game.get(RichSearchFeatures.KEY) instanceof Map<?,?> m?m:Map.of();
        for(Object value:list(rich.get("fullTextState"))) state.add("rules",value);
        for(Object value:list(rich.get("state"))) state.add("rich",value);
        var richActions=rich.get("actions") instanceof Map<?,?> m?m:Map.of();
        var textActions=rich.get("fullTextActions") instanceof Map<?,?> m?m:Map.of();
        rows.add(state.finish());
        if(index!=null) {
            Map<ActionSearch.Answer,Integer> hints=Map.of();
            if(context!=null && prompt.get("engineDecision") instanceof Map<?,?> decision
                    && decision.get(PlanHints.KEY) instanceof List<?> matched) {
                hints=new HashMap<>();
                for(Object item:matched) if(item instanceof Map<?,?> hint && hint.get("action") instanceof String action
                        && hint.get("code") instanceof Integer code)
                    hints.put(new ActionSearch.Answer(action,hint.get("value")),code);
            }
            cards(null,index,"cardsView1",prompt.get("cardsView1"),null);cards(null,index,"cardsView2",prompt.get("cardsView2"),null);
            for(Object entry:answers) {
                var answer=(Map<?,?>)entry;Object action=answer.get("action"),value=answer.get("value");
                var row=new Row(buckets);row.add("action",action);
                if("sendPlayerUUID".equals(action)) {
                    var target=index.get(Objects.toString(value,""));
                    row.add("zone",target==null?"unknown":target.zone());
                    if(target!=null && target.card()!=null) {
                        features(row,target.zone(),target.card());roles(row,context,target.zone(),target.card());
                    }
                    String id=Objects.toString(value,"");
                    for(Object detail:list(textActions.get(id))) row.add("rules",detail);
                    for(Object detail:list(richActions.get(id))) row.add("rich",detail);
                } else row.add("answer",value);
                if(!hints.isEmpty() && action instanceof String kind) {
                    Integer code=hints.get(new ActionSearch.Answer(kind,value));
                    if(code!=null) row.addId(buckets+code-1);
                }
                rows.add(row.finish());
            }
        }
        return rows;
    }
}
