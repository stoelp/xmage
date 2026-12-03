package mtg.ai;

import java.lang.reflect.*;
import java.util.*;

/** Serializes client DTOs, never arbitrary engine Game/Player/Ability objects. */
final class ViewJson {
    // Cache reflection metadata only, never DTOs or observation values. ClassValue
    // keeps this thread-safe without retaining unloaded view classes forever.
    static final ClassValue<List<Field>> FIELDS=new ClassValue<>() {
        @Override protected List<Field> computeValue(Class<?> view) {
            List<Field> fields=new ArrayList<>();
            for(Class<?> type=view;type!=Object.class;type=type.getSuperclass()) {
                for(Field field:type.getDeclaredFields()) {
                    if(Modifier.isStatic(field.getModifiers()) || Modifier.isTransient(field.getModifiers())
                            || field.isSynthetic() || field.getName().equals("userData")) continue;
                    field.setAccessible(true);fields.add(field);
                }
            }
            return List.copyOf(fields);
        }
    };
    private enum Scope { FULL, GAME, PLAYER, ZONE, GROUP }
    static Object of(Object value) {return of(value,new IdentityHashMap<>(),Scope.FULL,false,false);}
    static Object compactValue(mage.view.GameView value) {return of(value,new IdentityHashMap<>(),Scope.GAME,false,false);}
    // The engine adds top-level fields after serialization. Freeze nested DTO
    // containers in place so caching the completed view doesn't rebuild them.
    static Object withFrozenChildren(mage.view.GameView value) {
        return of(value,new IdentityHashMap<>(),Scope.FULL,true,false);
    }
    private static Scope fieldScope(Scope scope,String field) {
        return switch(scope) {
            case FULL -> Scope.FULL;
            case GAME -> field.equals("players")?Scope.PLAYER:CompactSearchView.GAME_ZONES.contains(field)?Scope.ZONE:
                CompactSearchView.GROUPED_ZONES.contains(field)?Scope.GROUP:CompactSearchView.GAME.contains(field)?Scope.FULL:null;
            case PLAYER -> CompactSearchView.PLAYER_ZONES.contains(field)?Scope.ZONE:
                CompactSearchView.PLAYER.contains(field)?Scope.FULL:null;
            case GROUP -> field.equals("cards")?Scope.ZONE:field.equals("name")?Scope.FULL:null;
            case ZONE -> CompactSearchView.CARD.contains(field)?Scope.FULL:null;
        };
    }
    private static Map<String,Object> fields(Map<?,?> input,IdentityHashMap<Object,Boolean> visiting,Scope scope,
                                             boolean freezeChildren) {
        var result=new LinkedHashMap<String,Object>(capacity(input.size()));
        for(var entry:input.entrySet())
            result.put(entry.getKey().toString(),of(entry.getValue(),visiting,scope,freezeChildren,freezeChildren));
        return result;
    }
    private static int capacity(int size) {return (int)Math.min(1L+(size*4L)/3,Integer.MAX_VALUE);}

    private static Object of(Object value,IdentityHashMap<Object,Boolean> visiting,Scope scope,
                             boolean freezeChildren,boolean freezeThis) {
        if (value == null || value instanceof String || value instanceof Boolean) return value;
        if (value instanceof Number) return freezeThis?FrozenJson.freeze(value):value;
        if (value instanceof UUID || value instanceof Enum<?>) return value instanceof Enum<?> ? ((Enum<?>) value).name() : value.toString();
        if (value instanceof Date) return ((Date) value).getTime();
        if (value instanceof mage.MageInt) return value.toString();
        if (value instanceof mage.abilities.icon.CardIcon) {
            var icon=(mage.abilities.icon.CardIcon)value;
            var result=EngineMain.map("cardIconType",icon.getIconType().name(),"text",icon.getText(),"hint",icon.getHint());
            return freezeThis?FrozenJson.ownMap(result):result;
        }
        if (visiting.put(value, true) != null) throw new IllegalArgumentException("Cycle in view DTO: " + value.getClass());
        try {
            // ExileView extends CardsView (a Map) but also names a grouped
            // zone. Handle it before Map so consumers receive the same wrapper
            // as revealed/looked-at zones instead of losing all exile cards.
            if (value instanceof mage.view.ExileView exile) {
                var cards=fields(exile,visiting,scope==Scope.GROUP?Scope.ZONE:Scope.FULL,freezeChildren);
                var result=EngineMain.map("name",exile.getName(),"id",of(exile.getId(),visiting,Scope.FULL,freezeChildren,freezeChildren),
                        "cards",freezeChildren?FrozenJson.ownMap(cards):cards);
                return freezeThis?FrozenJson.ownMap(result):result;
            }
            if (value instanceof Map<?,?> map) {
                var result=fields(map,visiting,scope,freezeChildren);
                return freezeThis?FrozenJson.ownMap(result):result;
            }
            if (value instanceof Iterable<?> items) {
                var result=items instanceof Collection<?> sized?new ArrayList<Object>(sized.size()):new ArrayList<Object>();
                for(Object item:items) result.add(of(item,visiting,scope,freezeChildren,freezeChildren));
                return freezeThis?FrozenJson.ownList(result):result;
            }
            if (value.getClass().isArray()) {
                int size=Array.getLength(value);
                var result=new ArrayList<Object>(size);
                for(int i=0;i<size;i++) result.add(of(Array.get(value,i),visiting,scope,freezeChildren,freezeChildren));
                return freezeThis?FrozenJson.ownList(result):result;
            }
            String name = value.getClass().getName();
            if (!(name.startsWith("mage.view.") || name.equals("mage.ObjectColor") || name.equals("mage.Mana")
                  || name.equals("mage.players.PlayableObjectsList") || name.startsWith("mage.players.PlayableObjectStats")
                  || name.equals("mage.players.PlayableObjectRecord")
                  || name.startsWith("mage.util.")))
                throw new IllegalArgumentException("Not a supported view DTO: " + name);
            var fields=FIELDS.get(value.getClass());
            Map<String,Object> result=new LinkedHashMap<>(scope==Scope.FULL?capacity(fields.size()):16);
            for(Field field:fields) {
                Scope child=fieldScope(scope,field.getName());
                if(child!=null) result.putIfAbsent(field.getName(),of(field.get(value),visiting,child,freezeChildren,freezeChildren));
            }
            return freezeThis?FrozenJson.ownMap(result):result;
        } catch (IllegalAccessException e) { throw new IllegalStateException(e); }
        finally { visiting.remove(value); }
    }
}
