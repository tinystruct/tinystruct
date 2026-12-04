package org.tinystruct.application;

import org.junit.jupiter.api.Test;
import org.tinystruct.Application;

import java.lang.reflect.Proxy;

import static org.junit.jupiter.api.Assertions.*;

class ContainerTest {

    private static Application stub() {
        return (Application) Proxy.newProxyInstance(Application.class.getClassLoader(),
                new Class<?>[]{Application.class}, (proxy, method, args) -> null);
    }

    @Test
    void evictsLeastRecentlyUsedBeyondCapacity() {
        Container container = new Container(3);
        container.put("a", stub());
        container.put("b", stub());
        container.put("c", stub());
        container.get("a"); // order by last use is now b, c, a
        container.put("d", stub());

        // Over capacity: trim to 90% of 3 (= 2), dropping the two least recently used.
        assertEquals(2, container.size());
        assertFalse(container.containsKey("b"));
        assertFalse(container.containsKey("c"));
        assertTrue(container.containsKey("a"), "recently used entry must survive");
        assertTrue(container.containsKey("d"));
    }

    @Test
    void concurrentGetAndPutNeverFailAndStayBounded() throws Exception {
        Container container = new Container(500);
        int threads = 8;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        java.util.List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int seed = t;
            futures.add(pool.submit(() -> {
                java.util.Random random = new java.util.Random(seed);
                for (int i = 0; i < 20_000; i++) {
                    String key = "k" + random.nextInt(5_000);
                    if (random.nextBoolean()) {
                        container.put(key, stub());
                    } else {
                        container.get(key);
                    }
                }
            }));
        }
        for (java.util.concurrent.Future<?> f : futures) {
            f.get(); // rethrows any exception from eviction, e.g. a broken sort
        }
        pool.shutdown();
        // Racing puts may overshoot while one thread evicts; the next eviction pass corrects it.
        assertTrue(container.size() <= 500 + threads, "size: " + container.size());
    }

    @Test
    void sizeStaysBoundedUnderManyKeys() {
        Container container = new Container(100);
        for (int i = 0; i < 10_000; i++) {
            container.put("session" + i + "en_US/app", stub());
        }
        // Eviction trims to 90% of capacity, so the size stays within (90, 100].
        assertTrue(container.size() <= 100, "size: " + container.size());
        assertTrue(container.size() > 90, "size: " + container.size());
    }

    @Test
    void removeContextDropsAllClonesOfThatSession() {
        Container container = new Container(10);
        container.put("S1en_US/app1", stub());
        container.put("S1zh_CN/app2", stub());
        container.put("S2en_US/app1", stub());

        container.removeContext("S1");

        assertEquals(1, container.size());
        assertTrue(container.containsKey("S2en_US/app1"));
    }
}
