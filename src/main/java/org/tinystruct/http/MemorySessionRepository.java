package org.tinystruct.http;

import org.tinystruct.ApplicationRuntimeException;
import org.tinystruct.system.Settings;
import org.tinystruct.system.scheduling.Scheduler;
import org.tinystruct.system.scheduling.TimeIterator;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TimerTask;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Bounded in-process {@link SessionRepository} backed by a {@link ConcurrentHashMap}
 * with lock-free LRU eviction once capacity ({@code session.max.count} or
 * {@code -Dtinystruct.session.max}, default 10,000) is exceeded.
 */
public class MemorySessionRepository implements SessionRepository {

    public static final String MAX_SESSIONS_PROPERTY = "tinystruct.session.max";
    public static final String MAX_SESSIONS_SETTING = "session.max.count";
    static final int DEFAULT_MAX_SESSIONS = 10_000;

    private static final Logger logger = Logger.getLogger(MemorySessionRepository.class.getName());

    private final ConcurrentHashMap<String, Entry> sessions = new ConcurrentHashMap<>();
    private final SessionManager manager;
    private final int maxSessions;
    private final AtomicLong clock = new AtomicLong();
    private final AtomicBoolean evicting = new AtomicBoolean(false);

    private static final class Entry {
        final Session session;
        volatile long lastAccess;

        Entry(Session session, long lastAccess) {
            this.session = session;
            this.lastAccess = lastAccess;
        }
    }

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

    public MemorySessionRepository(SessionManager sessionManager) {
        this(sessionManager, resolveConfiguredMaxSessions(), true);
    }

    MemorySessionRepository(SessionManager sessionManager, int maxSessions) {
        this(sessionManager, maxSessions, false);
    }

    private MemorySessionRepository(SessionManager sessionManager, int maxSessions, boolean scheduleValidator) {
        this.manager = sessionManager;
        this.maxSessions = Math.max(1, maxSessions);
        if (scheduleValidator) {
            Scheduler.getInstance().schedule(new ExpirationValidator(), new TimeIterator(0, 0, 0), 1000);
        }
    }

    private static int resolveConfiguredMaxSessions() {
        String configured = new Settings().get(MAX_SESSIONS_SETTING);
        if (configured != null && !configured.trim().isEmpty()) {
            try {
                int parsed = Integer.parseInt(configured.trim());
                if (parsed > 0) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
                logger.warning("Ignoring invalid " + MAX_SESSIONS_SETTING + "=" + configured);
            }
        }
        return Integer.getInteger(MAX_SESSIONS_PROPERTY, DEFAULT_MAX_SESSIONS);
    }

    public int maxSessions() {
        return maxSessions;
    }

    public int size() {
        return sessions.size();
    }

    @Override
    public Session findById(String sessionId) {
        if (sessionId == null) {
            return null;
        }
        Entry entry = sessions.get(sessionId);
        if (entry == null) {
            return null;
        }
        if (entry.session.isExpired()) {
            if (sessions.remove(sessionId, entry) && manager != null) {
                manager.fireEvent(new SessionEvent(SessionEvent.Type.DESTROYED, entry.session));
            }
            return null;
        }
        entry.lastAccess = clock.incrementAndGet();
        return entry.session;
    }

    @Override
    public Session create(String sessionId) {
        Session session = new MemorySession(sessionId);
        sessions.put(sessionId, new Entry(session, clock.incrementAndGet()));
        if (manager != null) {
            manager.fireEvent(new SessionEvent(SessionEvent.Type.CREATED, session));
        }
        if (sessions.size() > maxSessions) {
            evict();
        }
        return session;
    }

    @Override
    public void delete(String sessionId) {
        if (sessionId == null) {
            return;
        }
        Entry removed = sessions.remove(sessionId);
        if (removed != null && manager != null) {
            manager.fireEvent(new SessionEvent(SessionEvent.Type.DESTROYED, removed.session));
        }
    }

    private void evict() {
        if (!evicting.compareAndSet(false, true)) {
            return;
        }
        try {
            // First purge any already-expired sessions
            List<Map.Entry<String, Entry>> expired = new ArrayList<>();
            for (Map.Entry<String, Entry> e : sessions.entrySet()) {
                if (e.getValue().session.isExpired()) {
                    expired.add(e);
                }
            }
            for (Map.Entry<String, Entry> e : expired) {
                if (sessions.remove(e.getKey(), e.getValue()) && manager != null) {
                    manager.fireEvent(new SessionEvent(SessionEvent.Type.DESTROYED, e.getValue().session));
                }
            }

            int target = maxSessions - Math.max(1, maxSessions / 10);
            int excess = sessions.size() - target;
            if (excess <= 0) {
                return;
            }

            List<Candidate> candidates = new ArrayList<>(sessions.size());
            for (Map.Entry<String, Entry> e : sessions.entrySet()) {
                candidates.add(new Candidate(e.getKey(), e.getValue(), e.getValue().lastAccess));
            }
            candidates.sort(Comparator.comparingLong(c -> c.stamp));
            for (int i = 0, removed = 0; removed < excess && i < candidates.size(); i++) {
                Candidate oldest = candidates.get(i);
                if (oldest.entry.lastAccess == oldest.stamp
                        && sessions.remove(oldest.key, oldest.entry)) {
                    removed++;
                    if (manager != null) {
                        manager.fireEvent(new SessionEvent(SessionEvent.Type.DESTROYED, oldest.entry.session));
                    }
                    logger.fine("Session " + oldest.key + " evicted (LRU capacity limit).");
                }
            }
        } finally {
            evicting.set(false);
        }
    }

    private final class ExpirationValidator extends TimerTask {
        @Override
        public void run() {
            sessions.forEach((sessionId, entry) -> {
                try {
                    if (entry.session.isExpired()) {
                        delete(sessionId);
                    }
                } catch (ApplicationRuntimeException e) {
                    // An uncaught exception would cancel the shared Timer thread and stop all eviction.
                    logger.log(Level.WARNING, "Session expiry failed for " + sessionId, e);
                }
            });
        }
    }
}
