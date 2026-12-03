package mtg.ai;

import java.io.Serializable;
import java.util.*;

/** Detached, order-preserving JSON fragments safe to share only as read-only values. */
final class FrozenJson {
    private static final class FrozenMap extends AbstractMap<Object,Object> implements Serializable {
        private static final long serialVersionUID=1L;
        private final Map<Object,Object> values;
        private transient volatile String[] sortedStringKeys;
        @SuppressWarnings("unchecked") FrozenMap(Map<?,?> values) {
            this.values=Collections.unmodifiableMap((Map<Object,Object>)values);
        }
        String[] sortedStringKeys() {
            var keys=sortedStringKeys;
            if(keys!=null) return keys;
            keys=sortStringKeys(values);sortedStringKeys=keys;return keys;
        }
        @Override public Set<Entry<Object,Object>> entrySet() {return values.entrySet();}
        @Override public int size() {return values.size();}
        @Override public Object get(Object key) {return values.get(key);}
        @Override public boolean containsKey(Object key) {return values.containsKey(key);}
    }
    private static final class FrozenList extends AbstractList<Object> implements RandomAccess,Serializable {
        private static final long serialVersionUID=1L;
        private final List<Object> values;
        FrozenList(List<Object> values) {this.values=values;}
        @Override public Object get(int index) {return values.get(index);}
        @Override public int size() {return values.size();}
    }
    private static final class FrozenSet extends AbstractSet<Object> implements Serializable {
        private static final long serialVersionUID=1L;
        private final Set<Object> values;
        FrozenSet(Set<Object> values) {this.values=Collections.unmodifiableSet(values);}
        @Override public Iterator<Object> iterator() {return values.iterator();}
        @Override public int size() {return values.size();}
    }
    // Read-only internal array. Mutable maps must compute their order afresh.
    static String[] sortedStringKeys(Map<?,?> map) {
        return map instanceof FrozenMap frozen?frozen.sortedStringKeys():sortStringKeys(map);
    }
    private static String[] sortStringKeys(Map<?,?> map) {
        var keys=new String[map.size()];int i=0;
        for(var key:map.keySet()) {
            if(!(key instanceof String text)) return null;
            keys[i++]=text;
        }
        Arrays.sort(keys);return keys;
    }
    // Ownership transfer for freshly allocated serializers' containers whose
    // children are already detached. Never pass an externally owned container.
    private static final FrozenMap EMPTY_MAP=new FrozenMap(Collections.emptyMap());
    private static final FrozenList EMPTY_LIST=new FrozenList(List.of());
    @SuppressWarnings("unchecked") static <K> Map<K,Object> ownMap(Map<K,Object> values) {
        return (Map<K,Object>)(Map<?,?>)(values.isEmpty()?EMPTY_MAP:new FrozenMap(values));
    }
    static List<Object> ownList(List<Object> values) {return values.isEmpty()?EMPTY_LIST:new FrozenList(values);}

    @SuppressWarnings("unchecked") static <T> T freeze(T value) {
        if(value instanceof FrozenMap || value instanceof FrozenList || value instanceof FrozenSet) return value;
        if(value instanceof Map<?,?> map) {
            var copy=new LinkedHashMap<Object,Object>();map.forEach((key,item) -> copy.put(freeze(key),freeze(item)));
            return (T)ownMap(copy);
        }
        if(value instanceof List<?> list) {
            var copy=new ArrayList<Object>(list.size());for(var item:list) copy.add(freeze(item));
            return (T)ownList(copy);
        }
        if(value instanceof Set<?> set) {
            var copy=new LinkedHashSet<Object>();for(var item:set) copy.add(freeze(item));
            return (T)new FrozenSet(copy);
        }
        if(value==null || value instanceof String || value instanceof Boolean || value instanceof Character
                || value instanceof UUID || value instanceof Enum<?>) return value;
        if(value instanceof Number number) {
            if(number instanceof Byte || number instanceof Short || number instanceof Integer || number instanceof Long
                    || number instanceof Float || number instanceof Double || number instanceof java.math.BigInteger
                    || number instanceof java.math.BigDecimal) return value;
            return (T)new java.math.BigDecimal(number.toString()); // Detach mutable Number implementations.
        }
        throw new IllegalArgumentException("Non-JSON fragment value: "+value.getClass().getName());
    }
}
