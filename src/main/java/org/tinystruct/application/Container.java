package org.tinystruct.application;

import org.tinystruct.Application;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

/**
 * Container for the per-context application clones.
 * <p>
 * The container is bounded and lock-free. Each entry records when it was last used; once the
 * container grows past {@link #maxEntries()}, one thread evicts the least recently used tenth.
 * Concurrent puts can briefly push the size slightly over the limit before eviction runs.
 * Clones are also removed when their session ends (see {@link #removeContext}). Evicting a clone
 * is safe because {@code AbstractApplication.init(Context)} recreates it on the next request.
 *
 * @author James M. ZHOU
 */
public final class Container {
    /** System property that overrides the default capacity. */
    public static final String MAX_ENTRIES_PROPERTY = "tinystruct.container.max";
    static final int DEFAULT_MAX_ENTRIES = 10_000;

    private static final Logger logger = Logger.getLogger(Container.class.getName());

    private final int maxEntries;
    private final ConcurrentHashMap<String, Entry> applicationMap = new ConcurrentHashMap<>(16);
    // Monotonic access counter; gives a strict LRU order without relying on clock resolution.
    private final AtomicLong clock = new AtomicLong();
    // Ensures only one thread runs an eviction pass at a time; others carry on without waiting.
    private final AtomicBoolean evicting = new AtomicBoolean(false);

    private static final class Entry {
        final Application app;
        volatile long lastAccess;

        Entry(Application app, long lastAccess) {
            this.app = app;
            this.lastAccess = lastAccess;
        }
    }

    /** Immutable view of an entry taken at eviction time. */
    private static final class Candidate {
        final String key;
        final Entry entry;
        final long stamp;

        Candidate(String key, Entry entry, long stamp) {
            this.key = key;
            this.entry = entry;
            this.stamp = stamp;
        }
    }

    private Container() {
        this(Integer.getInteger(MAX_ENTRIES_PROPERTY, DEFAULT_MAX_ENTRIES));
    }

    Container(int maxEntries) {
        this.maxEntries = Math.max(1, maxEntries);
    }

    /**
     * Get the singleton instance of Container.
     *
     * @return The singleton instance.
     */
    public static Container getInstance() {
        return SingletonHolder.container;
    }

    /**
     * Returns the capacity of this container.
     *
     * @return the maximum number of clones held at once
     */
    public int maxEntries() {
        return maxEntries;
    }

    /**
     * Returns the number of clones currently held.
     *
     * @return the current size
     */
    public int size() {
        return applicationMap.size();
    }

    /**
     * Put an application into the container.
     *
     * @param appId The ID of the application.
     * @param app   The application instance to put.
     */
    public void put(String appId, Application app) {
        applicationMap.put(appId, new Entry(app, clock.incrementAndGet()));
        if (applicationMap.size() > maxEntries) {
            evict();
        }
    }

    /**
     * Check if the container contains an application with the given ID.
     *
     * @param appId The ID of the application.
     * @return True if the container contains the application, otherwise false.
     */
    public boolean containsKey(String appId) {
        return applicationMap.containsKey(appId);
    }

    /**
     * Get an application from the container by its ID.
     *
     * @param appId The ID of the application.
     * @return The application instance, or null if not found.
     */
    public Application get(String appId) {
        Entry entry = applicationMap.get(appId);
        if (entry == null) {
            return null;
        }
        entry.lastAccess = clock.incrementAndGet();
        return entry.app;
    }

    /**
     * Remove an application from the container by its ID.
     *
     * @param appId The ID of the application to remove.
     */
    public void remove(String appId) {
        applicationMap.remove(appId);
    }

    /**
     * Remove every clone that belongs to the given context (session) id.
     * Keys start with the context id.
     *
     * @param contextId the context or session id
     */
    public void removeContext(String contextId) {
        if (contextId == null || contextId.isEmpty()) {
            return;
        }
        applicationMap.keySet().removeIf(key -> key.startsWith(contextId));
    }

    /**
     * Removes the least recently used entries until the size is back to 90% of capacity.
     * Evicting a batch rather than one entry keeps the sort cost amortized.
     */
    private void evict() {
        if (!evicting.compareAndSet(false, true)) {
            return; // another thread is already evicting
        }
        try {
            int target = maxEntries - Math.max(1, maxEntries / 10);
            int excess = applicationMap.size() - target;
            if (excess <= 0) {
                return;
            }
            // Snapshot each stamp first: other threads keep updating lastAccess, and sorting on a
            // value that changes mid-sort can make List.sort throw IllegalArgumentException.
            List<Candidate> candidates = new ArrayList<>(applicationMap.size());
            for (Map.Entry<String, Entry> e : applicationMap.entrySet()) {
                candidates.add(new Candidate(e.getKey(), e.getValue(), e.getValue().lastAccess));
            }
            candidates.sort(Comparator.comparingLong(c -> c.stamp));
            for (int i = 0; i < excess && i < candidates.size(); i++) {
                Candidate oldest = candidates.get(i);
                // Remove only if it is still the same entry and was not used since the snapshot.
                if (oldest.entry.lastAccess == oldest.stamp
                        && applicationMap.remove(oldest.key, oldest.entry)) {
                    logger.fine(oldest.key + " evicted.");
                }
            }
        } finally {
            evicting.set(false);
        }
    }

    private static final class SingletonHolder {
        static final Container container = new Container();
    }
}