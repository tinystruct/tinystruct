package org.tinystruct.valve;

import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.sync.RedisCommands;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.LinkedList;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ValveP1SecurityTest {

    @Test
    @SuppressWarnings("unchecked")
    void distributedRedisLockUsesUniqueOwnerTokenAndPreventsCrossClientHijack() throws Exception {
        // Simulate Redis key-value store matching lock.lua and unlock.lua semantics
        Map<String, String> redisStore = new ConcurrentHashMap<>();
        AtomicReference<String> lastTtlArg = new AtomicReference<>();

        RedisCommands<String, String> commands = mock(RedisCommands.class);
        // lock.lua: eval(script, INTEGER, new String[]{key, owner}, ttlMs)
        when(commands.eval(anyString(), eq(ScriptOutputType.INTEGER), any(String[].class), anyString()))
                .thenAnswer(inv -> {
                    String[] keys = inv.getArgument(2);
                    String ttl = inv.getArgument(3);
                    lastTtlArg.set(ttl);
                    // Validate TTL is numeric milliseconds (not e.g. "SECONDS")
                    long parsedTtl = Long.parseLong(ttl);
                    assertTrue(parsedTtl > 0);

                    String key = keys[0];
                    String owner = keys[1];
                    String current = redisStore.putIfAbsent(key, owner);
                    if (current == null || current.equals(owner)) {
                        return 1L;
                    }
                    return 0L;
                });

        // unlock.lua: eval(script, INTEGER, key, owner)
        when(commands.eval(anyString(), eq(ScriptOutputType.INTEGER), anyString(), anyString()))
                .thenAnswer(inv -> {
                    String key = inv.getArgument(2);
                    String owner = inv.getArgument(3);
                    return redisStore.remove(key, owner) ? 1L : 0L;
                });

        DistributedRedisLock clientA = new DistributedRedisLock(commands, "order-lock-1", 5_000L);
        DistributedRedisLock clientB = new DistributedRedisLock(commands, "order-lock-1", 5_000L);
        assertNotEquals(clientA.ownerValue(), clientB.ownerValue(),
                "Distinct DistributedRedisLock instances must have unique owner tokens");

        // Client A acquires the lock
        assertTrue(clientA.tryLock());
        // Reentrant tryLock by same instance succeeds
        assertTrue(clientA.tryLock());

        // Client B cannot acquire or unlock Client A's lock
        assertFalse(clientB.tryLock());
        assertFalse(clientB.tryLock(30, TimeUnit.MILLISECONDS));
        assertEquals("5000", lastTtlArg.get(), "TTL passed to pexpire must be numeric milliseconds");
        clientB.unlock();
        assertEquals(clientA.ownerValue(), redisStore.get("order-lock-1"),
                "Non-owner unlock() must not delete Client A's lock in Redis");

        // A holds the lock twice: the inner unlock keeps it, the outer one releases it.
        clientA.unlock();
        assertEquals(clientA.ownerValue(), redisStore.get("order-lock-1"),
                "The inner unlock of a reentrant hold must not release the Redis key");
        assertFalse(clientB.tryLock());
        clientA.unlock();
        assertTrue(clientB.tryLock());
        clientB.unlock();
        assertFalse(redisStore.containsKey("order-lock-1"));

        // Two threads sharing one instance exclude each other.
        assertTrue(clientA.tryLock());
        java.util.concurrent.atomic.AtomicBoolean otherThreadGotIt = new java.util.concurrent.atomic.AtomicBoolean(true);
        Thread other = new Thread(() -> otherThreadGotIt.set(clientA.tryLock()));
        other.start();
        other.join();
        assertFalse(otherThreadGotIt.get(), "Another thread using the same instance must not acquire a held lock");
        clientA.unlock();
        assertFalse(redisStore.containsKey("order-lock-1"));
    }

    @Test
    void distributedHashMapSharesDeterministicLockIdAndSyncsRemovesAcrossInstances(@TempDir Path tempDir) throws Exception {
        Path sharedFile = tempDir.resolve("shared-dhm.data");

        try (DistributedHashMap<String> map1 = new DistributedHashMap<>(sharedFile.toString());
             DistributedHashMap<String> map2 = new DistributedHashMap<>(sharedFile.toString())) {

            assertEquals(36, map1.lockId().length());
            assertEquals(map1.lockId(), map2.lockId(),
                    "Separate DistributedHashMap instances on the same file must share the same deterministic lockId");

            Queue<String> q1 = new LinkedList<>();
            q1.add("v1");
            map1.put("k1", q1);

            Queue<String> q2 = new LinkedList<>();
            q2.add("v2");
            map2.put("k2", q2);

            assertNotNull(map2.get("k1"));
            assertNotNull(map1.get("k2"));

            // Removing k1 via map1 shrinks the file in place without breaking map2's handle
            assertNotNull(map1.remove("k1"));
            assertNull(map2.get("k1"), "map2 must observe removal performed by map1");
            assertEquals("v2", map2.get("k2").peek());
        }
    }

    @Test
    void distributedHashMapRejectsCorruptedHeaderLengthsWithoutOom(@TempDir Path tempDir) throws Exception {
        Path corruptedFile = tempDir.resolve("corrupted.data");
        try (RandomAccessFile raf = new RandomAccessFile(corruptedFile.toFile(), "rw")) {
            ByteBuffer buf = ByteBuffer.allocate(16);
            buf.putInt(1);           // 1 entry
            buf.putInt(1);           // VERSION = 1
            buf.putInt(Integer.MAX_VALUE); // forged huge keyLength
            buf.putInt(16);
            buf.flip();
            raf.getChannel().write(buf, 0);
        }

        assertThrows(IOException.class, () -> new DistributedHashMap<String>(corruptedFile.toString()),
                "Forged entry lengths exceeding file bounds must fail cleanly with IOException");
    }
}
