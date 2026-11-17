package mage.watchers;

import mage.game.Game;
import mage.game.events.GameEvent;
import mage.util.CopyOnReadMap;
import org.apache.log4j.LogManager;
import org.apache.log4j.Logger;

import java.io.Serializable;
import java.util.AbstractMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;

public class Watchers extends AbstractMap<String, Watcher> implements Serializable {
    private static final long serialVersionUID = 1L;
    private static final Logger logger = LogManager.getLogger(Watcher.class.getSimpleName());
    private Map<String, Watcher> watchers;

    public Watchers() {
        watchers = new HashMap<>();
    }

    @SuppressWarnings("unchecked")
    private Watchers(final Watchers source) {
        if (source.watchers instanceof CopyOnReadMap) {
            watchers = ((CopyOnReadMap<String, Watcher>) source.watchers).copy();
        } else {
            watchers = new HashMap<>();
            source.watchers.forEach((key, value) -> watchers.put(key, value.copy()));
        }
    }

    public Watchers copy() {
        return new Watchers(this);
    }

    /** Only call on a freshly detached search root, before any value escapes. */
    public void enableCopyOnRead() {
        if (!watchers.isEmpty() && !(watchers instanceof CopyOnReadMap)) {
            watchers = new CopyOnReadMap<>(watchers, Watcher::copy);
        }
    }

    /** Must add a copy of the original watcher, e.g. from an ability. */
    public void add(Watcher watcher) {
        putIfAbsent(watcher.getKey(), watcher);
    }

    @SuppressWarnings("unchecked")
    public void watch(GameEvent event, Game game) {
        if (watchers instanceof CopyOnReadMap) {
            ((CopyOnReadMap<String, Watcher>) watchers).forEachMatchingClass(
                    type -> Watcher.observes(type, event.getType()), watcher -> watcher.watch(event, game));
        } else {
            for (Watcher watcher : watchers.values()) {
                if (Watcher.observes(watcher.getClass(), event.getType())) {
                    watcher.watch(event, game);
                }
            }
        }
    }

    public void reset() {
        watchers.values().forEach(Watcher::reset);
    }

    @Override public int size() { return watchers.size(); }
    @Override public boolean containsKey(Object key) { return watchers.containsKey(key); }
    @Override public Watcher put(String key, Watcher value) { return watchers.put(key, value); }
    @Override public Watcher remove(Object key) { return watchers.remove(key); }
    @Override public void clear() { watchers.clear(); }
    @Override public Set<Entry<String, Watcher>> entrySet() { return watchers.entrySet(); }
    @Override public Watcher putIfAbsent(String key, Watcher value) { return watchers.putIfAbsent(key, value); }
    @Override public boolean remove(Object key, Object value) { return watchers.remove(key, value); }
    @Override public boolean replace(String key, Watcher oldValue, Watcher newValue) { return watchers.replace(key, oldValue, newValue); }
    @Override public Watcher replace(String key, Watcher value) { return watchers.replace(key, value); }
    @Override public void replaceAll(BiFunction<? super String, ? super Watcher, ? extends Watcher> function) { watchers.replaceAll(function); }
    @Override public Watcher computeIfAbsent(String key, Function<? super String, ? extends Watcher> function) { return watchers.computeIfAbsent(key, function); }
    @Override public Watcher computeIfPresent(String key, BiFunction<? super String, ? super Watcher, ? extends Watcher> function) { return watchers.computeIfPresent(key, function); }
    @Override public Watcher compute(String key, BiFunction<? super String, ? super Watcher, ? extends Watcher> function) { return watchers.compute(key, function); }
    @Override public Watcher merge(String key, Watcher value, BiFunction<? super Watcher, ? super Watcher, ? extends Watcher> function) { return watchers.merge(key, value, function); }
    @Override public void forEach(BiConsumer<? super String, ? super Watcher> action) { watchers.forEach(action); }

    @Override
    public Watcher get(Object key) {
        if (containsKey(key)) {
            return watchers.get(key);
        }
        logger.error(key + " not found in watchers", new Throwable());
        return null;
    }

    // Optional observer queries must not emit the diagnostic from get().
    @Override
    public Watcher getOrDefault(Object key, Watcher defaultValue) {
        return watchers.getOrDefault(key, defaultValue);
    }
}
