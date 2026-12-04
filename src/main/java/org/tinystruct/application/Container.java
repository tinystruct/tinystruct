package org.tinystruct.application;

import org.tinystruct.Application;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Container for the per-context application clones.
 * <p>
 * The container is bounded: once it holds {@link #maxEntries()} clones, the least recently used
 * one is evicted. Clones are also removed when their session ends (see {@link #removeContext}).
 * Evicting a clone is safe because {@code AbstractApplication.init(Context)} recreates it on the
 * next request.
 *
 * @author James M. ZHOU
 */
public final class Container {
    /** System property that overrides the default capacity. */
    public static final String MAX_ENTRIES_PROPERTY = "tinystruct.container.max";
    static final int DEFAULT_MAX_ENTRIES = 10_000;

    private static final Logger logger = Logger.getLogger(Container.class.getName());

    private final int maxEntries;
    // Access-ordered so the eldest entry is the least recently used one. Guarded by "this".
    private final Map<String, Application> applicationMap;

    private Container() {
        this(Integer.getInteger(MAX_ENTRIES_PROPERTY, DEFAULT_MAX_ENTRIES));
    }

    Container(int maxEntries) {
        this.maxEntries = Math.max(1, maxEntries);
        this.applicationMap = new LinkedHashMap<String, Application>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Application> eldest) {
                boolean evict = size() > Container.this.maxEntries;
                if (evict) {
                    logger.fine(eldest.getKey() + " evicted.");
                }
                return evict;
            }
        };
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
    public synchronized int size() {
        return applicationMap.size();
    }

    /**
     * Put an application into the container.
     *
     * @param appId The ID of the application.
     * @param app   The application instance to put.
     */
    public synchronized void put(String appId, Application app) {
        applicationMap.put(appId, app);
    }

    /**
     * Check if the container contains an application with the given ID.
     *
     * @param appId The ID of the application.
     * @return True if the container contains the application, otherwise false.
     */
    public synchronized boolean containsKey(String appId) {
        return applicationMap.containsKey(appId);
    }

    /**
     * Get an application from the container by its ID.
     *
     * @param appId The ID of the application.
     * @return The application instance, or null if not found.
     */
    public synchronized Application get(String appId) {
        return applicationMap.get(appId);
    }

    /**
     * Remove an application from the container by its ID.
     *
     * @param appId The ID of the application to remove.
     */
    public synchronized void remove(String appId) {
        applicationMap.remove(appId);
    }

    /**
     * Remove every clone that belongs to the given context (session) id.
     * Keys start with the context id.
     *
     * @param contextId the context or session id
     */
    public synchronized void removeContext(String contextId) {
        if (contextId == null || contextId.isEmpty()) {
            return;
        }
        Iterator<String> keys = applicationMap.keySet().iterator();
        while (keys.hasNext()) {
            if (keys.next().startsWith(contextId)) {
                keys.remove();
            }
        }
    }

    private static final class SingletonHolder {
        static final Container container = new Container();
    }
}
