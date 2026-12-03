package mtg.ai;

import java.util.*;
import mage.util.CardUtil;
import mage.util.Copyable;

/** Immutable keys and copy-on-read values in an already detached search snapshot.
 * Unexposed nested maps/objects are immutable templates. No value-returning
 * API may expose a template, including entries, removals and replaced values.
 * Install only after the root's ordinary deep copy has isolated live aliases.
 */
final class DeferredCopyMap<K,V> extends AbstractMap<K,V>
        implements Copyable<DeferredCopyMap<K,V>>, java.io.Serializable {
    private static final long serialVersionUID=1L;
    private Map<K,V> values;
    private final Set<K> owned=new HashSet<>();
    private Set<K> exclusive;
    private boolean sharedBacking;
    DeferredCopyMap(Map<K,V> detached) {this(new LinkedHashMap<>(detached),false);}
    private DeferredCopyMap(Map<K,V> values, boolean sharedBacking) {
        this.values=values;this.sharedBacking=sharedBacking;
    }
    private void detachBacking() {
        if(sharedBacking) {values=new LinkedHashMap<>(values);sharedBacking=false;}
    }
    @Override public synchronized DeferredCopyMap<K,V> copy() {
        if(owned.isEmpty()) {
            // No value has escaped. Complete templates (including their key
            // table) can be shared until a reader exposes a mutable value.
            sharedBacking=true;exclusive=null;
            return new DeferredCopyMap<>(values,true);
        }
        var result=new DeferredCopyMap<K,V>(values);
        exclusive=null;
        result.exclusive=new HashSet<>(owned);
        for(K key:owned) result.values.put(key,CardUtil.deepCopyObject(values.get(key)));
        return result;
    }
    @SuppressWarnings("unchecked") @Override public synchronized V get(Object key) {
        V value=values.get(key);
        if(value!=null && !owned.contains(key) && !immutable(value)) {
            detachBacking();
            if(exclusive==null || !exclusive.remove(key)) value=CardUtil.deepCopyObject(value);
            values.put((K)key,value);owned.add((K)key);
        }
        return value;
    }
    private static boolean immutable(Object value) {
        return value instanceof String || value instanceof UUID || value instanceof Boolean || value instanceof Integer
            || value instanceof Long || value instanceof Double || value instanceof Float || value instanceof Short
            || value instanceof Byte || value instanceof Character;
    }
    @Override public synchronized int size() {return values.size();}
    @Override public synchronized boolean containsKey(Object key) {return values.containsKey(key);}
    @Override public synchronized V put(K key,V value) {
        V previous=get(key);detachBacking();values.put(key,value);
        if(value!=null && !immutable(value)) owned.add(key);else owned.remove(key);
        if(exclusive!=null) exclusive.remove(key);return previous;
    }
    @Override public synchronized V remove(Object key) {
        V previous=get(key);detachBacking();values.remove(key);owned.remove(key);if(exclusive!=null) exclusive.remove(key);return previous;
    }
    @Override public synchronized void clear() {
        if(sharedBacking) {values=new LinkedHashMap<>();sharedBacking=false;}else values.clear();
        owned.clear();exclusive=null;
    }
    @Override public Set<Entry<K,V>> entrySet() {
        return new AbstractSet<>() {
            @Override public int size() {return DeferredCopyMap.this.size();}
            @Override public void clear() {DeferredCopyMap.this.clear();}
            @Override public Iterator<Entry<K,V>> iterator() {
                List<K> keys;
                synchronized(DeferredCopyMap.this) {keys=new ArrayList<>(values.keySet());}
                var iterator=keys.iterator();
                return new Iterator<>() {
                    K current;boolean removable;
                    public boolean hasNext() {return iterator.hasNext();}
                    public Entry<K,V> next() {
                        K key=iterator.next();current=key;removable=true;
                        return new Entry<>() {
                            public K getKey() {return key;}
                            public V getValue() {return DeferredCopyMap.this.get(key);}
                            public V setValue(V value) {return DeferredCopyMap.this.put(key,value);}
                            public boolean equals(Object other) {
                                return other instanceof Entry<?,?> entry && Objects.equals(key,entry.getKey())
                                    && Objects.equals(getValue(),entry.getValue());
                            }
                            public int hashCode() {return Objects.hashCode(key)^Objects.hashCode(getValue());}
                        };
                    }
                    public void remove() {
                        if(!removable) throw new IllegalStateException();
                        synchronized(DeferredCopyMap.this) {
                            detachBacking();values.remove(current);owned.remove(current);if(exclusive!=null) exclusive.remove(current);
                        }
                        removable=false;
                    }
                };
            }
        };
    }
}
