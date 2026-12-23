package org.tinystruct.valve;

import org.tinystruct.ApplicationException;
import org.tinystruct.ApplicationRuntimeException;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Distributed lock implementation based on the File system.
 * Usage:
 * 
 * <pre>
 * {@code
 * Lock lock = new DistributedLock();
 * ...
 * try {
 *    lock.lock();
 *    // Critical section
 *    logger.info(Thread.currentThread().getName() + " is performing a task with Lock#" + lock.id());
 * } finally {
 *    lock.unlock();
 * }
 * }
 * </pre>
 *
 * @author James Zhou
 */
public class DistributedLock implements Lock {
    /**
     * Per-lockId fair in-process gates shared across all {@link DistributedLock} instances with
     * the same ID. Without this, releasing a lock wakes every waiter via {@link Watcher} at once
     * and lets the releasing thread immediately re-acquire it, so under contention unlucky threads
     * can starve and time out. Entries are reference-counted atomically via
     * {@link ConcurrentHashMap#compute} and removed as soon as no thread holds or waits on an ID.
     * Reentrancy is tracked per instance: a second instance with the same ID does not inherit
     * the hold, even on the same thread.
     */
    private static final ConcurrentHashMap<String, LocalLockEntry> LOCAL_LOCKS = new ConcurrentHashMap<>();

    private static final class LocalLockEntry {
        final ReentrantLock lock = new ReentrantLock(true);
        int refs = 0; // guarded by LOCAL_LOCKS.compute(id, ...)
    }

    private final String id;
    private final Watcher watcher;
    private volatile Thread owner;
    private volatile int holdCount = 0;
    private LocalLockEntry localEntry;

    private static final Logger logger = Logger.getLogger(DistributedLock.class.getName());

    private static LocalLockEntry retainLocalLock(String lockId) {
        return LOCAL_LOCKS.compute(lockId, (k, existing) -> {
            LocalLockEntry entry = existing != null ? existing : new LocalLockEntry();
            entry.refs++;
            return entry;
        });
    }

    private static void releaseLocalLockRef(String lockId, LocalLockEntry entry) {
        LOCAL_LOCKS.compute(lockId, (k, existing) -> {
            if (existing != entry) {
                return existing;
            }
            entry.refs--;
            return entry.refs == 0 ? null : entry;
        });
    }

    /**
     * Package-private hook for tests verifying that per-ID fair gates are cleaned up when idle.
     */
    static int activeLocalLockCount() {
        return LOCAL_LOCKS.size();
    }

    /**
     * Constructor to create a new DistributedLock instance with a random UUID as
     * the lock ID.
     */
    public DistributedLock() {
        this.id = UUID.randomUUID().toString();
        this.watcher = Watcher.getInstance();
        // Set event listener.
        this.watcher.addListener(new Watcher.LockEventListener(this));
    }

    /**
     * Constructor to create a new DistributedLock instance with a specified lock
     * ID.
     *
     * @param idb Byte array representing the lock ID.
     */
    public DistributedLock(byte[] idb) {
        this.id = new LockKey(idb).value();
        this.watcher = Watcher.getInstance();
        // Set event listener.
        this.watcher.addListener(new Watcher.LockEventListener(this));
    }

    public DistributedLock(String lockId) {
        this(lockId.getBytes());
    }

    /**
     * Acquires the lock. If the lock is not available, it waits until the lock is
     * released.
     */
    @Override
    public void lock() {
        Thread current = Thread.currentThread();
        // Check for reentrant lock
        if (current == owner) {
            holdCount++;
            return;
        }

        LocalLockEntry entry = retainLocalLock(this.id);
        entry.lock.lock();
        boolean acquired = false;
        try {
            while (!acquireDistributedLock(1, TimeUnit.SECONDS)) {
                logger.log(Level.FINE, "Waiting for lock to be released...");
            }
            this.localEntry = entry;
            acquired = true;
        } catch (ApplicationException e) {
            throw new ApplicationRuntimeException("Failed to acquire lock", e);
        } finally {
            if (!acquired) {
                entry.lock.unlock();
                releaseLocalLockRef(this.id, entry);
            }
        }
    }

    /**
     * Attempts to acquire the lock without waiting. Returns true if the lock was
     * acquired successfully.
     */
    @Override
    public boolean tryLock() {
        try {
            return tryLock(0L, TimeUnit.SECONDS);
        } catch (ApplicationException e) {
            logger.severe("Error while attempting to lock: " + e.getMessage());
            throw new ApplicationRuntimeException(e.getMessage(), e.getCause());
        }
    }

    /**
     * Attempts to acquire the lock within the specified waiting time.
     *
     * @param timeout The maximum time to wait for the lock.
     * @param unit    The time unit of the timeout parameter.
     * @return True if the lock was acquired successfully within the specified time,
     *         false otherwise.
     * @throws ApplicationException If an error occurs during lock acquisition.
     */
    @Override
    public boolean tryLock(long timeout, TimeUnit unit) throws ApplicationException {
        Thread current = Thread.currentThread();
        // Check for reentrant lock
        if (current == owner) {
            holdCount++;
            return true;
        }

        long deadline = timeout > 0 ? System.nanoTime() + unit.toNanos(timeout) : 0L;
        LocalLockEntry entry = retainLocalLock(this.id);
        boolean gateAcquired = false;
        boolean distributedAcquired = false;
        try {
            // Timed tryLock(0, NANOSECONDS) honors the fair queue order, unlike no-arg tryLock().
            gateAcquired = timeout <= 0
                    ? entry.lock.tryLock(0L, TimeUnit.NANOSECONDS)
                    : entry.lock.tryLock(timeout, unit);
            if (!gateAcquired) {
                return false;
            }

            if (timeout <= 0) {
                distributedAcquired = acquireDistributedLock(0L, TimeUnit.NANOSECONDS);
            } else {
                long remaining = deadline - System.nanoTime();
                distributedAcquired = remaining > 0
                        ? acquireDistributedLock(remaining, TimeUnit.NANOSECONDS)
                        : acquireDistributedLock(0L, TimeUnit.NANOSECONDS);
            }

            if (distributedAcquired) {
                this.localEntry = entry;
            }
            return distributedAcquired;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.severe("Error while waiting for lock: " + e.getMessage());
            throw new ApplicationException(e.getMessage(), e);
        } finally {
            if (!distributedAcquired) {
                if (gateAcquired) {
                    entry.lock.unlock();
                }
                releaseLocalLockRef(this.id, entry);
            }
        }
    }

    private boolean acquireDistributedLock(long timeout, TimeUnit unit) throws ApplicationException {
        Thread current = Thread.currentThread();
        long deadline = timeout > 0 ? System.nanoTime() + unit.toNanos(timeout) : 0;

        while (true) {
            // Check deadline before attempting to acquire
            if (timeout > 0) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return false;
                }
            }

            synchronized (this.id.intern()) {
                // Check for reentrant lock
                if (current == owner) {
                    holdCount++;
                    return true;
                }

                // If the lock is not currently held by anyone, acquire it
                if (!watcher.watch(this)) {
                    this.watcher.register(this);
                    this.owner = current;
                    this.holdCount = 1;
                    return true;
                }
            }

            // Lock is held by another thread or process - wait outside the synchronized block
            if (timeout <= 0) {
                return false;
            }

            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return false;
            }

            try {
                if (!watcher.waitFor(this.id, remaining, TimeUnit.NANOSECONDS)) {
                    return false;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                logger.severe("Error while waiting for lock: " + e.getMessage());
                throw new ApplicationException(e.getMessage(), e.getCause());
            }
            // Loop back to try acquiring the lock again
        }
    }

    /**
     * Releases the lock.
     */
    @Override
    public void unlock() {
        Thread current = Thread.currentThread();
        LocalLockEntry entryToRelease = null;
        try {
            synchronized (this.id.intern()) {
                if (owner == null)
                    return;
                if (current != owner) {
                    throw new IllegalMonitorStateException(
                            "Thread " + current.getName() +
                                    " attempting to unlock while not holding the lock");
                }

                if (--holdCount == 0) {
                    entryToRelease = this.localEntry;
                    this.localEntry = null;
                    owner = null;
                    try {
                        watcher.unregister(this);
                    } catch (ApplicationException e) {
                        logger.severe("Error while unlocking: " + e);
                        throw new ApplicationRuntimeException(e.getMessage(), e.getCause());
                    }
                }
            }
        } finally {
            if (entryToRelease != null) {
                entryToRelease.lock.unlock();
                releaseLocalLockRef(this.id, entryToRelease);
            }
        }
    }

    /**
     * Gets the ID of the lock.
     *
     * @return The lock ID.
     */
    @Override
    public String id() {
        return this.id;
    }

    /**
     * Checks if two DistributedLock objects are equal.
     *
     * @param obj The object to compare with.
     * @return True if the objects are equal, false otherwise.
     */
    @Override
    public boolean equals(Object obj) {
        if (this == obj)
            return true;
        if (obj == null || getClass() != obj.getClass())
            return false;
        DistributedLock other = (DistributedLock) obj;
        return Objects.equals(id, other.id);
    }

    /**
     * Calculates the hash code of the DistributedLock object.
     *
     * @return The hash code.
     */
    @Override
    public int hashCode() {
        return Objects.hash(id);
    }
}
