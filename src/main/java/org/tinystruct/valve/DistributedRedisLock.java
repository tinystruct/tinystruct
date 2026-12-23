package org.tinystruct.valve;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import org.tinystruct.ApplicationException;
import org.tinystruct.ApplicationRuntimeException;
import org.tinystruct.system.Configuration;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Distributed lock backed by Redis.
 * <p>
 * Each instance generates a random token, and each thread stores that token plus its thread id
 * in Redis ({@link #ownerValue}), so only the thread that acquired {@link #id} can release it,
 * even when several threads share one instance. The lock is reentrant per thread: nested
 * acquisitions are counted locally and only the outermost {@link #unlock()} deletes the key.
 *
 * @author James Zhou
 */
public class DistributedRedisLock implements Lock, AutoCloseable {
    private static final Logger logger = Logger.getLogger(DistributedRedisLock.class.getName());
    private static final long DEFAULT_LEASE_TTL_MS = 30_000L;
    private static final long RETRY_POLL_INTERVAL_MS = 5L;

    private static String lockScript;
    private static String unlockScript;

    static {
        try (InputStream stream = Objects.requireNonNull(DistributedRedisLock.class.getResource("/lock.lua")).openStream()) {
            lockScript = new String(stream.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            logger.log(Level.SEVERE, "Load lock.lua error.", e);
        }

        try (InputStream stream = Objects.requireNonNull(DistributedRedisLock.class.getResource("/unlock.lua")).openStream()) {
            unlockScript = new String(stream.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            logger.log(Level.SEVERE, "Load unlock.lua error.", e);
        }
    }

    private final RedisURI uri;
    private final RedisClient client;
    private final StatefulRedisConnection<String, String> connection;
    private final RedisCommands<String, String> commands;
    private final String id;
    private final String ownerValue;
    private final long leaseTtlMs;

    public DistributedRedisLock() {
        this(UUID.randomUUID().toString());
    }

    public DistributedRedisLock(String id) {
        this.uri = RedisURI.Builder.redis("127.0.0.1", 6379)
                .withDatabase(0)
                .withTimeout(Duration.ofSeconds(60))
                .build();
        this.client = RedisClient.create(this.uri);
        this.connection = this.client.connect();
        this.commands = this.connection.sync();
        this.id = Objects.requireNonNull(id, "Lock id cannot be null");
        this.ownerValue = UUID.randomUUID().toString();
        this.leaseTtlMs = DEFAULT_LEASE_TTL_MS;
    }

    public DistributedRedisLock(Configuration<String> settings) {
        this(settings, UUID.randomUUID().toString());
    }

    public DistributedRedisLock(Configuration<String> settings, String id) {
        RedisURI.Builder builder = RedisURI.Builder.redis(settings.get("redis.host"), Integer.parseInt(settings.get("redis.port")))
                .withDatabase(1)
                .withTimeout(Duration.ofSeconds(60));

        String password = settings.get("redis.password");
        if (password != null && !password.isEmpty()) {
            builder.withAuthentication("redis", password.toCharArray());
        }

        this.uri = builder.build();
        this.client = RedisClient.create(this.uri);
        this.connection = this.client.connect();
        this.commands = this.connection.sync();
        this.id = Objects.requireNonNull(id, "Lock id cannot be null");
        this.ownerValue = UUID.randomUUID().toString();
        this.leaseTtlMs = parseLeaseTtl(settings != null ? settings.get("redis.lock.ttl.ms") : null);
    }

    /**
     * Package-private constructor for unit testing with a mock or shared {@link RedisCommands}.
     */
    DistributedRedisLock(RedisCommands<String, String> commands, String id, long leaseTtlMs) {
        this.uri = null;
        this.client = null;
        this.connection = null;
        this.commands = Objects.requireNonNull(commands, "commands");
        this.id = Objects.requireNonNull(id, "id");
        this.ownerValue = UUID.randomUUID().toString();
        this.leaseTtlMs = leaseTtlMs > 0 ? leaseTtlMs : DEFAULT_LEASE_TTL_MS;
    }

    private static long parseLeaseTtl(String configured) {
        if (configured != null && !configured.trim().isEmpty()) {
            try {
                long parsed = Long.parseLong(configured.trim());
                if (parsed > 0) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
                // fall back to default
            }
        }
        return DEFAULT_LEASE_TTL_MS;
    }

    /**
     * The value stored in Redis for the current thread. It is per thread, not per instance: with
     * one token per instance, lock.lua treats every thread sharing the instance as the owner and
     * lets them all in at once.
     */
    String ownerValue() {
        return this.ownerValue + ":" + Thread.currentThread().getId();
    }

    /**
     * How often the current thread holds this lock. Redis keeps a single key per lock, so nested
     * acquisitions are counted here and only the outermost {@link #unlock()} deletes the key.
     */
    private final ThreadLocal<int[]> holds = ThreadLocal.withInitial(() -> new int[1]);

    private boolean evalLock(long ttlMs) {
        Object result = this.commands.eval(
                lockScript,
                ScriptOutputType.INTEGER,
                new String[]{this.id, ownerValue()},
                String.valueOf(Math.max(1L, ttlMs)));
        return result instanceof Number && ((Number) result).longValue() == 1L;
    }

    /** Counts a nested acquisition by the thread that already holds the lock. */
    private boolean reenter() {
        int[] count = holds.get();
        if (count[0] > 0) {
            count[0]++;
            return true;
        }
        return false;
    }

    private boolean acquired(boolean acquired) {
        if (acquired) {
            holds.get()[0] = 1;
        }
        return acquired;
    }

    @Override
    public void lock() {
        if (reenter()) {
            return;
        }
        while (!evalLock(this.leaseTtlMs)) {
            try {
                Thread.sleep(RETRY_POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ApplicationRuntimeException("Interrupted while waiting for Redis lock", e);
            }
        }
        acquired(true);
    }

    @Override
    public boolean tryLock() {
        return reenter() || acquired(evalLock(this.leaseTtlMs));
    }

    @Override
    public boolean tryLock(long timeout, TimeUnit timeUnit) throws ApplicationException {
        Objects.requireNonNull(timeUnit, "timeUnit cannot be null");
        if (reenter()) {
            return true;
        }
        if (timeout <= 0) {
            return acquired(evalLock(this.leaseTtlMs));
        }
        long waitMs = Math.max(1L, timeUnit.toMillis(timeout));
        long effectiveLeaseMs = Math.max(this.leaseTtlMs, waitMs);
        long deadline = System.nanoTime() + timeUnit.toNanos(timeout);
        while (true) {
            if (evalLock(effectiveLeaseMs)) {
                return acquired(true);
            }
            long remainingNs = deadline - System.nanoTime();
            if (remainingNs <= 0) {
                return false;
            }
            long sleepMs = Math.min(RETRY_POLL_INTERVAL_MS, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNs)));
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ApplicationException("Interrupted while waiting for Redis lock", e);
            }
        }
    }

    /**
     * Releases one hold. The Redis key is deleted only when the outermost hold of the current
     * thread is released; a thread that does not hold the lock changes nothing.
     */
    @Override
    public void unlock() {
        int[] count = holds.get();
        if (count[0] == 0) {
            return; // not held by this thread (e.g. unlock after a failed tryLock)
        }
        if (--count[0] > 0) {
            return;
        }
        holds.remove();
        Object result = this.commands.eval(unlockScript, ScriptOutputType.INTEGER, this.id, ownerValue());
        if (!(result instanceof Number) || ((Number) result).longValue() != 1L) {
            logger.warning("Redis lock " + this.id + " was no longer held at unlock; its lease of "
                    + this.leaseTtlMs + " ms may have expired during the critical section.");
        }
    }

    @Override
    public String id() {
        return this.id;
    }

    @Override
    public void close() {
        try {
            if (this.connection != null) {
                this.connection.close();
            }
        } finally {
            if (this.client != null) {
                this.client.shutdown();
            }
        }
    }
}
