package mage.util;

import java.io.Serializable;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Search snapshots only: immutable keys and unexposed mutable value templates.
 * The initial map must belong exclusively to a freshly detached snapshot. Every
 * value-returning API detaches before exposure. Previously exposed values must
 * be copied eagerly on forks, since callers may retain and mutate aliases.
 * This is copy-on-read, NOT general copy-on-write or a live-game wrapper.
 */
public final class CopyOnReadMap<K, V> extends AbstractMap<K, V>
        implements Copyable<CopyOnReadMap<K, V>>, Serializable {
    private static final long serialVersionUID = 1L;

    @FunctionalInterface
    public interface Copier<V> extends Serializable {
        V copy(V value);
    }

    private final Map<K, V> values;
    private final Set<K> owned = new HashSet<>();
    // Fresh copies have no caller aliases yet. A nested fork may publish them
    // as immutable templates instead of deep-copying them a second time.
    private Set<K> exclusive;
    private final Copier<V> copier;

    public CopyOnReadMap(Map<K, V> detached, Copier<V> copier) {
        this.values = detached instanceof LinkedHashMap ? new LinkedHashMap<>() : new HashMap<>();
        // Match the engine's ordinary default-capacity copy loops. HashMap's
        // map constructor can compact small maps and change watcher dispatch order.
        detached.forEach(values::put);
        this.copier = copier;
    }

    @Override
    public synchronized CopyOnReadMap<K, V> copy() {
        CopyOnReadMap<K, V> result = new CopyOnReadMap<>(values, copier);
        exclusive = null; // Both maps must detach before exposing a shared template.
        if (!owned.isEmpty()) result.exclusive = new HashSet<>(owned);
        for (K key : owned) {
            V value = values.get(key);
            result.values.put(key, value == null ? null : copier.copy(value));
        }
        return result;
    }

    @Override
    @SuppressWarnings("unchecked")
    public synchronized V get(Object key) {
        V value = values.get(key);
        if (value != null && !owned.contains(key)) {
            if (exclusive == null || !exclusive.remove(key)) value = copier.copy(value);
            values.put((K) key, value);
            owned.add((K) key);
        }
        return value;
    }

    @Override public synchronized int size() { return values.size(); }
    @Override public synchronized boolean containsKey(Object key) { return values.containsKey(key); }
    @Override public synchronized V put(K key, V value) {
        V previous = get(key);
        values.put(key, value);
        owned.add(key);
        if (exclusive != null) exclusive.remove(key);
        return previous;
    }
    @Override public synchronized V remove(Object key) {
        V previous = get(key);
        values.remove(key);
        owned.remove(key);
        if (exclusive != null) exclusive.remove(key);
        return previous;
    }
    @Override public synchronized void clear() { values.clear(); owned.clear(); exclusive = null; }

    /** Class-only predicate cannot observe or mutate an unowned template. */
    public synchronized void forEachMatchingClass(Predicate<Class<?>> predicate, Consumer<V> action) {
        for (Map.Entry<K, V> entry : values.entrySet()) {
            V value = entry.getValue();
            if (value != null && predicate.test(value.getClass())) {
                action.accept(get(entry.getKey()));
            }
        }
    }

    @Override
    public Set<Entry<K, V>> entrySet() {
        return new AbstractSet<Entry<K, V>>() {
            @Override public int size() { return CopyOnReadMap.this.size(); }
            @Override public void clear() { CopyOnReadMap.this.clear(); }
            @Override public Iterator<Entry<K, V>> iterator() {
                // Iterate keys, not templates. Keep backing-map fail-fast behavior
                // and iterator removal semantics without exposing mutable values.
                Iterator<K> keys = values.keySet().iterator();
                return new Iterator<Entry<K, V>>() {
                    K current;
                    @Override public boolean hasNext() { return keys.hasNext(); }
                    @Override public Entry<K, V> next() {
                        K key = keys.next();
                        current = key;
                        return new Entry<K, V>() {
                            @Override public K getKey() { return key; }
                            @Override public V getValue() { return CopyOnReadMap.this.get(key); }
                            @Override public V setValue(V value) { return CopyOnReadMap.this.put(key, value); }
                            @Override public boolean equals(Object other) {
                                if (!(other instanceof Entry)) return false;
                                Entry<?, ?> entry = (Entry<?, ?>) other;
                                return Objects.equals(key, entry.getKey()) && Objects.equals(getValue(), entry.getValue());
                            }
                            @Override public int hashCode() { return Objects.hashCode(key) ^ Objects.hashCode(getValue()); }
                        };
                    }
                    @Override public void remove() {
                        keys.remove();
                        owned.remove(current);
                        if (exclusive != null) exclusive.remove(current);
                    }
                };
            }
        };
    }
}
