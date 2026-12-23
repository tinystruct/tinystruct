package org.tinystruct.valve;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.util.LinkedList;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test class for DistributedHashMap
 */
public class DistributedHashMapTests {
    private static final Logger logger = Logger.getLogger(DistributedHashMapTests.class.getName());
    private DistributedHashMap<String> map;
    // Per-test backing file. The no-arg constructor uses one fixed file in the working
    // directory, so a file that survived an earlier test (File.delete() fails silently on
    // Windows while any handle is still open) or an interrupted run would be loaded by the
    // next test and leak entries into it, e.g. testMultipleInstances' two keys showing up
    // in testConcurrentAccess' final size check.
    private String dataFile;
    private static final String TEST_KEY = "testKey";
    private static final String TEST_VALUE = "testValue";

    @BeforeEach
    void setUp() throws IOException {
        dataFile = "distributed-hash-map-test-" + java.util.UUID.randomUUID() + ".data";
        map = new DistributedHashMap<>(dataFile);
    }

    @AfterEach
    void tearDown() throws Exception {
        // All instances in a test share dataFile, so every handle opened during the test must be
        // closed before the file can actually be deleted - Windows refuses to delete an open file.
        map.close();

        // Clean up any test files
        File[] files = new File(".").listFiles((dir, name) -> name.endsWith(".data"));
        if (files != null) {
            for (File file : files) {
                file.delete();
            }
        }
    }

    @Test
    void testBasicOperations() {
        Queue<String> queue = new LinkedList<>();
        queue.add(TEST_VALUE);

        // Test put
        assertNull(map.put(TEST_KEY, queue));
        
        // Test get
        Queue<String> retrieved = map.get(TEST_KEY);
        assertNotNull(retrieved);
        assertEquals(TEST_VALUE, retrieved.peek());

        // Test remove
        retrieved = map.remove(TEST_KEY);
        assertNotNull(retrieved);
        assertEquals(TEST_VALUE, retrieved.peek());
        assertNull(map.get(TEST_KEY));
    }

    @Test
    void testPersistence() throws Exception {
        // Put some data
        Queue<String> queue = new LinkedList<>();
        queue.add(TEST_VALUE);
        map.put(TEST_KEY, queue);

        // Create a new instance to test persistence
        try (DistributedHashMap<String> newMap = new DistributedHashMap<>(dataFile)) {
            // Verify data was loaded
            Queue<String> retrieved = newMap.get(TEST_KEY);
            assertNotNull(retrieved);
            assertEquals(TEST_VALUE, retrieved.peek());
        }
    }

    @Test
    void testClear() {
        // Add some data
        Queue<String> queue = new LinkedList<>();
        queue.add(TEST_VALUE);
        map.put(TEST_KEY, queue);
        
        // Clear the map
        map.clear();
        
        // Verify it's empty
        assertTrue(map.isEmpty());
        assertNull(map.get(TEST_KEY));
    }

    @Test
    void testConcurrentAccess() throws InterruptedException {
        int threadCount = 10;
        // Each put/remove takes the map's distributed (file-backed, fsync'd) lock, which is
        // real cross-process-safe I/O rather than an in-memory primitive - deliberately
        // expensive per acquisition. Kept low enough that 10 threads serialized through it
        // still finish well inside the timeouts below.
        int operationsPerThread = 20;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch latch = new CountDownLatch(threadCount);
        // executor.submit() swallows anything thrown in a worker, which would otherwise only
        // show up indirectly as leftover entries in the final size check. Collect them instead.
        Queue<Throwable> failures = new java.util.concurrent.ConcurrentLinkedQueue<>();

        for (int i = 0; i < threadCount; i++) {
            final int threadId = i;
            executor.submit(() -> {
                try {
                    for (int j = 0; j < operationsPerThread; j++) {
                        String key = "key-" + threadId + "-" + j;
                        Queue<String> queue = new LinkedList<>();
                        queue.add("value-" + threadId + "-" + j);
                        
                        // Perform operations
                        map.put(key, queue);
                        assertNotNull(map.get(key));
                        map.remove(key);
                        assertNull(map.get(key));
                    }
                } catch (Throwable t) {
                    failures.add(t);
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(30, TimeUnit.SECONDS));
        executor.shutdown();
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        if (!failures.isEmpty()) {
            AssertionError error = new AssertionError(failures.size() + " worker thread(s) failed; first: " + failures.peek());
            failures.forEach(error::addSuppressed);
            throw error;
        }
        assertEquals(0, map.size());
    }

    @Test
    void testLargeValues() {
        int queueSize = 1000;
        Queue<String> largeQueue = new LinkedList<>();
        for (int i = 0; i < queueSize; i++) {
            largeQueue.add("Value-" + i);
        }

        // Put large queue
        map.put(TEST_KEY, largeQueue);

        // Verify all values
        Queue<String> retrieved = map.get(TEST_KEY);
        assertNotNull(retrieved);
        assertEquals(queueSize, retrieved.size());
        for (int i = 0; i < queueSize; i++) {
            assertEquals("Value-" + i, retrieved.poll());
        }
    }

    @Test
    void testMultipleInstances() throws Exception {
        // Create two instances
        try (DistributedHashMap<String> map1 = new DistributedHashMap<>(dataFile);
             DistributedHashMap<String> map2 = new DistributedHashMap<>(dataFile)) {

            // Test concurrent access from different instances
            Queue<String> queue1 = new LinkedList<>();
            queue1.add("value1");
            map1.put("key1", queue1);

            Queue<String> queue2 = new LinkedList<>();
            queue2.add("value2");
            map2.put("key2", queue2);

            // Verify both instances can see all data
            assertNotNull(map1.get("key2"));
            assertNotNull(map2.get("key1"));
            assertEquals("value1", map2.get("key1").peek());
            assertEquals("value2", map1.get("key2").peek());
        }
    }

    @Test
    void testNonAsciiKeysSurviveReload() throws Exception {
        Queue<String> queue = new LinkedList<>();
        queue.add(TEST_VALUE);
        map.put("café-中文", queue);
        // A second put reloads the file; the first key must still be there.
        map.put("other", new LinkedList<>(queue));
        assertNotNull(map.get("café-中文"));

        try (DistributedHashMap<String> reopened = new DistributedHashMap<>(dataFile)) {
            assertNotNull(reopened.get("café-中文"));
        }
    }

    @Test
    void testErrorConditions() {
        // Test null key
        assertThrows(NullPointerException.class, () -> map.put(null, new LinkedList<>()));

        // Test null value
        assertThrows(NullPointerException.class, () -> map.put(TEST_KEY, null));

        // Test removing non-existent key
        assertNull(map.remove("nonexistent"));
    }
} 