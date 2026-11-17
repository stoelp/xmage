package mage.util;

import org.junit.Test;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import static org.junit.Assert.*;

public class CopyOnReadMapTest {
    private static final AtomicInteger copies = new AtomicInteger();
    private static final class Box implements Serializable {
        final List<Integer> values = new ArrayList<>(Arrays.asList(1));
        Box copy() {
            copies.incrementAndGet();
            Box copy = new Box();
            copy.values.clear();
            copy.values.addAll(values);
            return copy;
        }
    }
    private CopyOnReadMap<String, Box> root() {
        Map<String, Box> values = new LinkedHashMap<>();
        values.put("a", new Box());
        values.put("b", new Box());
        copies.set(0);
        return new CopyOnReadMap<>(values, Box::copy);
    }

    @Test public void forksAreLazyAndAllExposedValuesDetach() {
        List<Consumer<CopyOnReadMap<String, Box>>> mutations = Arrays.asList(
                map -> map.get("a").values.add(2),
                map -> map.getOrDefault("a", null).values.add(2),
                map -> map.values().iterator().next().values.add(2),
                map -> map.entrySet().iterator().next().getValue().values.add(2),
                map -> ((Box) map.values().toArray()[0]).values.add(2),
                map -> map.remove("a").values.add(2),
                map -> map.put("a", new Box()).values.add(2),
                map -> map.putIfAbsent("a", new Box()).values.add(2),
                map -> map.replace("a", new Box()).values.add(2),
                map -> map.entrySet().iterator().next().setValue(new Box()).values.add(2),
                map -> map.compute("a", (key, box) -> { box.values.add(2); return box; }),
                map -> map.computeIfPresent("a", (key, box) -> { box.values.add(2); return box; }),
                map -> map.merge("a", new Box(), (old, value) -> { old.values.add(2); return old; }),
                map -> map.replaceAll((key, box) -> { box.values.add(2); return box; }),
                map -> map.forEach((key, box) -> box.values.add(2)));
        for (Consumer<CopyOnReadMap<String, Box>> mutation : mutations) {
            CopyOnReadMap<String, Box> root = root();
            CopyOnReadMap<String, Box> branch = root.copy();
            CopyOnReadMap<String, Box> sibling = root.copy();
            assertEquals(0, copies.get());
            assertTrue(branch.containsKey("a"));
            assertEquals(2, branch.size());
            assertEquals(Arrays.asList("a", "b"), new ArrayList<>(branch.keySet()));
            assertEquals(0, copies.get());
            mutation.accept(branch);
            assertEquals(Arrays.asList(1), root.get("a").values);
            assertEquals(Arrays.asList(1), sibling.get("a").values);
        }
    }

    @Test public void retainedAliasesAndNestedForksStayIsolated() {
        CopyOnReadMap<String, Box> root = root();
        Box alias = root.get("a");
        CopyOnReadMap<String, Box> fork = root.copy();
        alias.values.add(2);
        assertEquals(Arrays.asList(1), fork.get("a").values);
        Box childAlias = fork.get("a");
        CopyOnReadMap<String, Box> nested = fork.copy();
        childAlias.values.add(3);
        assertEquals(Arrays.asList(1), nested.get("a").values);
        assertEquals(3, copies.get());
    }

    @Test public void nestedUnexposedCopiesDoNotClonePrivateValuesTwice() {
        CopyOnReadMap<String, Box> root = root();
        Box escaped = root.get("a");
        copies.set(0);
        CopyOnReadMap<String, Box> child = root.copy();
        assertEquals(1, copies.get());
        CopyOnReadMap<String, Box> grandchild = child.copy();
        CopyOnReadMap<String, Box> sibling = child.copy();
        assertEquals(1, copies.get());
        escaped.values.add(2);
        child.get("a").values.add(3);
        assertEquals(Arrays.asList(1), grandchild.get("a").values);
        assertEquals(Arrays.asList(1), sibling.get("a").values);
        assertEquals(Arrays.asList(1, 3), child.get("a").values);
        // If no nested fork published the private clone, first access is free.
        copies.set(0);
        CopyOnReadMap<String, Box> direct = root.copy();
        int cloned = copies.get();
        direct.get("a").values.add(4);
        assertEquals(cloned, copies.get());
    }

    @Test public void mapViewsRemoveAndReplaceWithoutTemplateLeaks() {
        CopyOnReadMap<String, Box> root = root();
        CopyOnReadMap<String, Box> branch = root.copy();
        Iterator<Map.Entry<String, Box>> entries = branch.entrySet().iterator();
        entries.next(); entries.remove();
        assertFalse(branch.containsKey("a"));
        assertEquals(0, copies.get());
        assertEquals(2, root.size());
        branch.put("null", null);
        assertTrue(branch.containsKey("null"));
        assertNull(branch.getOrDefault("null", new Box()));
        branch.values().removeIf(Objects::isNull);
        assertFalse(branch.containsKey("null"));
        branch.clear();
        assertTrue(branch.isEmpty());
        assertEquals(2, root.size());
    }

    @Test public void smallHashMapsKeepOrdinaryEngineCopyOrder() {
        Map<String, Box> source = new HashMap<>();
        for (String key : Arrays.asList("a", "b", "i", "j")) source.put(key, new Box());
        CopyOnReadMap<String, Box> root = new CopyOnReadMap<>(source, Box::copy);
        assertEquals(new ArrayList<>(source.keySet()), new ArrayList<>(root.keySet()));
        assertEquals(new ArrayList<>(source.keySet()), new ArrayList<>(root.copy().keySet()));
    }

    @Test public void classFilteringSkipsUnobservedTemplates() {
        CopyOnReadMap<String, Box> root = root();
        root.forEachMatchingClass(type -> false, box -> fail("Unobserved value escaped"));
        assertEquals(0, copies.get());
        root.forEachMatchingClass(type -> type == Box.class, box -> box.values.add(2));
        assertEquals(2, copies.get());
    }

    @Test public void serializationAndConcurrentSiblingCopies() throws Exception {
        CopyOnReadMap<String, Box> root = root();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream output = new ObjectOutputStream(bytes)) { output.writeObject(root); }
        CopyOnReadMap<String, Box> restored;
        try (ObjectInputStream input = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            restored = (CopyOnReadMap<String, Box>) input.readObject();
        }
        restored.get("a").values.add(2);
        assertEquals(Arrays.asList(1), root.get("a").values);
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 20; i++) futures.add(executor.submit(() -> {
                CopyOnReadMap<String, Box> child = root.copy();
                child.get("a").values.add(3);
                assertEquals(Arrays.asList(1), child.get("b").values);
            }));
            for (Future<?> future : futures) future.get(10, TimeUnit.SECONDS);
            assertEquals(Arrays.asList(1), root.get("a").values);
        } finally { executor.shutdownNow(); }
    }
}
