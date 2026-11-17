package mage.watchers;

import mage.constants.WatcherScope;
import mage.game.Game;
import mage.game.events.GameEvent;
import mage.util.CardUtil;

import java.io.Serializable;
import java.lang.reflect.*;
import java.util.*;

/**
 * watches for certain game events to occur and flags condition
 *
 * @author BetaSteward_at_googlemail.com
 */
public abstract class Watcher implements Serializable {

    protected UUID controllerId;
    protected UUID sourceId;
    protected boolean condition;
    protected final WatcherScope scope;

    public Watcher(WatcherScope scope) {
        this.scope = scope;
    }

    protected Watcher(final Watcher watcher) {
        this.condition = watcher.condition;
        this.controllerId = watcher.controllerId;
        this.sourceId = watcher.sourceId;
        this.scope = watcher.scope;
    }

    public UUID getControllerId() {
        return controllerId;
    }

    public void setControllerId(UUID controllerId) {
        this.controllerId = controllerId;
    }

    public UUID getSourceId() {
        return sourceId;
    }

    public void setSourceId(UUID sourceId) {
        this.sourceId = sourceId;
    }

    public String getKey() {
        switch (scope) {
            case GAME:
                return getBasicKey();
            case PLAYER:
                return controllerId + getBasicKey();
            case CARD:
                return sourceId + getBasicKey();
            default:
                throw new IllegalArgumentException("Unknown watcher scope: " + this.getClass().getSimpleName() + " - " + scope);
        }
    }

    public boolean conditionMet() {
        return condition;
    }

    public void reset() {
        condition = false;
    }

    protected String getBasicKey() {
        return getClass().getSimpleName();
    }

    public abstract void watch(GameEvent event, Game game);

    private static final class CopyMetadata {
        final Constructor<?> constructor;
        final Object[] arguments;
        final Field[] fields;

        CopyMetadata(Class<?> type) {
            Constructor<?>[] constructors = type.getDeclaredConstructors();
            // Typed implementations may also have a copy constructor.
            List<Constructor<?>> candidates = new ArrayList<>();
            for (Constructor<?> candidate : constructors) {
                if (candidate.getParameterCount() != 1 || candidate.getParameterTypes()[0] != type) {
                    candidates.add(candidate);
                }
            }
            if (candidates.size() != 1) {
                throw new IllegalStateException(type.getName() + " has ambiguous watcher constructors");
            }
            constructor = candidates.get(0);
            constructor.setAccessible(true);
            Class<?>[] parameters = constructor.getParameterTypes();
            arguments = new Object[parameters.length];
            for (int i = 0; i < parameters.length; i++) {
                if (parameters[i].isPrimitive()) {
                    arguments[i] = Array.get(Array.newInstance(parameters[i], 1), 0);
                }
            }
            List<Field> allFields = new ArrayList<>();
            for (Class<?> owner = type; owner != Object.class; owner = owner.getSuperclass()) {
                for (Field field : owner.getDeclaredFields()) {
                    if (!Modifier.isStatic(field.getModifiers())) {
                        field.setAccessible(true);
                        allFields.add(field);
                    }
                }
            }
            fields = allFields.toArray(new Field[0]);
        }
    }

    private static final ClassValue<CopyMetadata> COPY_METADATA = new ClassValue<CopyMetadata>() {
        @Override
        protected CopyMetadata computeValue(Class<?> type) {
            return new CopyMetadata(type);
        }
    };

    @SuppressWarnings("unchecked")
    public <T extends Watcher> T copy() {
        CopyMetadata metadata = COPY_METADATA.get(getClass());
        try {
            T watcher = (T) metadata.constructor.newInstance(metadata.arguments);
            for (Field field : metadata.fields) {
                field.set(watcher, CardUtil.deepCopyObject(field.get(this)));
            }
            return watcher;
        } catch (InstantiationException | IllegalAccessException | InvocationTargetException e) {
            throw new IllegalStateException("Can't copy watcher " + getClass().getName(), e);
        }
    }

    private static final ClassValue<Set<GameEvent.EventType>> EVENTS = new ClassValue<Set<GameEvent.EventType>>() {
        @Override
        protected Set<GameEvent.EventType> computeValue(Class<?> type) {
            WatcherEvents annotation = type.getDeclaredAnnotation(WatcherEvents.class);
            return annotation == null ? EnumSet.allOf(GameEvent.EventType.class)
                    : Collections.unmodifiableSet(new HashSet<>(Arrays.asList(annotation.value())));
        }
    };

    static boolean observes(Class<?> type, GameEvent.EventType event) {
        return EVENTS.get(type).contains(event);
    }

    public WatcherScope getScope() {
        return scope;
    }
}
