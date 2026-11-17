package mage;

import mage.constants.WatcherScope;
import mage.game.Game;
import mage.game.events.GameEvent;
import mage.watchers.*;
import mage.watchers.common.*;
import org.junit.Test;
import java.io.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public class WatcherSearchCopyTest {
    private static final AtomicInteger copies = new AtomicInteger();
    @WatcherEvents(GameEvent.EventType.DREW_CARD)
    public static class Observed extends Watcher {
        final Map<UUID, List<Integer>> history = new HashMap<>();
        int calls;
        public Observed() { super(WatcherScope.GAME); }
        @Override public void watch(GameEvent event, Game game) { calls++; }
        @Override public <T extends Watcher> T copy() { copies.incrementAndGet(); return super.copy(); }
    }
    public static class Child extends Observed {
        int extra;
        public Child() { super(); }
        @Override public void watch(GameEvent event, Game game) { super.watch(event, game); extra++; }
    }
    public static class Grandchild extends Child {
        public Grandchild() { super(); }
    }

    @Test public void eventFilteringIsNotInheritedAndReadsAndResetsDetach() {
        Watchers root = new Watchers();
        root.add(new Observed());
        root.add(new Child());
        root.enableCopyOnRead();
        copies.set(0);
        Watchers branch = root.copy();
        Watchers sibling = root.copy();
        assertEquals(0, copies.get());
        branch.watch(GameEvent.getEvent(GameEvent.EventType.LOST_LIFE, null, null), null);
        assertEquals(1, copies.get()); // Only the unannotated subclass.
        assertEquals(0, ((Observed) branch.get("Observed")).calls);
        assertEquals(1, ((Child) branch.get("Child")).extra);
        branch.watch(GameEvent.getEvent(GameEvent.EventType.DREW_CARD, null, null), null);
        assertEquals(1, ((Observed) branch.get("Observed")).calls);
        assertEquals(0, ((Observed) sibling.get("Observed")).calls);
        branch.reset(); // Always visits/detaches every watcher, independently of subscriptions.
        assertNotSame(branch.get("Observed"), root.get("Observed"));
        assertNull(branch.getOrDefault("missing", null));
        branch.computeIfAbsent("computed", key -> new Observed());
        assertTrue(branch.containsKey("computed"));
    }

    @Test public void cachedFallbackCopiesEveryAncestorAndNestedCollection() {
        Grandchild original = new Grandchild();
        UUID player = UUID.randomUUID();
        original.history.put(player, new ArrayList<>(Arrays.asList(7)));
        original.setControllerId(player);
        original.extra = 4;
        for (int i = 0; i < 10; i++) {
            Grandchild copy = original.copy();
            assertEquals(player, copy.getControllerId());
            assertEquals(4, copy.extra);
            copy.history.get(player).add(8);
            assertEquals(Arrays.asList(7), original.history.get(player));
        }
    }

    public static class DerivedLostLife extends PlayerLostLifeWatcher {
        final List<Integer> extra = new ArrayList<>();
        public DerivedLostLife() { super(); }
        @Override public void watch(GameEvent event, Game game) { super.watch(event, game); extra.add(1); }
    }

    @Test public void typedCopyFallbackPreservesUnknownSubclasses() {
        DerivedLostLife original = new DerivedLostLife();
        original.extra.add(7);
        DerivedLostLife copy = original.copy();
        copy.extra.add(8);
        assertEquals(Arrays.asList(7), original.extra);
        Watchers watchers = new Watchers();
        watchers.add(copy);
        watchers.watch(GameEvent.getEvent(GameEvent.EventType.DREW_CARD, null, null), null);
        assertEquals(Arrays.asList(7, 8, 1), copy.extra);
    }

    @Test public void typedCounterCopiesPreserveBothTurnsAndBaseState() {
        UUID player = UUID.randomUUID();
        PlayerLostLifeWatcher original = new PlayerLostLifeWatcher();
        original.setControllerId(player);
        original.watch(GameEvent.getEvent(GameEvent.EventType.LOST_LIFE, player, null, player, 3), null);
        original.reset();
        original.watch(GameEvent.getEvent(GameEvent.EventType.LOST_LIFE, player, null, player, 2), null);
        PlayerLostLifeWatcher copy = original.copy();
        assertEquals(player, copy.getControllerId());
        assertEquals(2, copy.getLifeLost(player));
        assertEquals(3, copy.getLifeLostLastTurn(player));
        copy.reset();
        assertEquals(2, original.getLifeLost(player));
        assertEquals(3, original.getLifeLostLastTurn(player));
    }

    private static final Class<?>[] DEFAULTS = {
        CastSpellLastTurnWatcher.class, PlayerLostLifeWatcher.class, FirstStrikeWatcher.class,
        BlockedAttackerWatcher.class, PlanarRollWatcher.class, AttackedThisTurnWatcher.class,
        CardsDrawnThisTurnWatcher.class, ManaSpentToCastWatcher.class, ManaPaidSourceWatcher.class,
        BlockingOrBlockedWatcher.class, EndStepCountWatcher.class, CommanderPlaysCountWatcher.class,
        CreaturesDiedWatcher.class, TemptedByTheRingWatcher.class, SpellsCastWatcher.class,
        AttackedOrBlockedThisCombatWatcher.class
    };

    @Test public void allDefaultTypedCopiesOwnCollectionsAndHaveAuditedSubscriptions() throws Exception {
        for (Class<?> type : DEFAULTS) {
            Watcher original = (Watcher) type.getConstructor().newInstance();
            original.setSourceId(UUID.randomUUID());
            Watcher copy = original.copy();
            assertEquals(type, copy.getClass());
            assertEquals(original.getSourceId(), copy.getSourceId());
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                field.setAccessible(true);
                Object value = field.get(original);
                if (value instanceof Collection || value instanceof Map) {
                    assertNotSame(type.getSimpleName() + "." + field.getName(), value, field.get(copy));
                    assertEquals(value, field.get(copy));
                }
            }
            Set<GameEvent.EventType> subscribed = new HashSet<>(Arrays.asList(type.getAnnotation(WatcherEvents.class).value()));
            byte[] before = serialize(original);
            for (GameEvent.EventType event : GameEvent.EventType.values()) {
                if (!subscribed.contains(event)) {
                    original.watch(GameEvent.getEvent(event, null, null), null);
                    assertArrayEquals(type.getSimpleName() + " unexpectedly observes " + event, before, serialize(original));
                }
            }
        }
    }

    private byte[] serialize(Object value) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream output = new ObjectOutputStream(bytes)) { output.writeObject(value); }
        return bytes.toByteArray();
    }
}
