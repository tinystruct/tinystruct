package org.tinystruct.http;

import org.tinystruct.system.Configuration;
import org.tinystruct.system.Settings;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

public final class SessionManager implements Monitor<SessionListener> {
    private static final Logger LOGGER = Logger.getLogger(SessionManager.class.getName());
    private static final Pattern SESSION_ID_PATTERN = Pattern.compile("[0-9A-F]{32}");
    private transient final List<SessionListener> listeners = new CopyOnWriteArrayList<>();
    private final SessionRepository repository;

    private SessionManager() {
        SessionRepository sessionRepository;
        Configuration<String> settings = new Settings();
        String repositoryName = settings.get("default.session.repository");
        if (repositoryName != null && !repositoryName.isEmpty()) {
            try {
                sessionRepository = (SessionRepository) Class.forName(repositoryName)
                        .getDeclaredConstructor(SessionManager.class)
                        .newInstance(this);
            } catch (Exception e) {
                sessionRepository = new MemorySessionRepository(this);
            }
        } else {
            sessionRepository = new MemorySessionRepository(this);
        }

        this.repository = sessionRepository;
    }

    public static SessionManager getInstance() {
        return SingletonHolder.manager;
    }

    public void fireEvent(SessionEvent event) {
        if (listeners.isEmpty()) {
            return;
        }
        for (SessionListener listener : listeners) {
            try {
                listener.onSessionEvent(event);
            } catch (RuntimeException e) {
                // A faulty listener must not break the caller, e.g. the expiry timer thread.
                LOGGER.log(Level.WARNING, "Session listener failed", e);
            }
        }
    }

    /**
     * Generates a new, unguessable session identifier (32 uppercase hex characters).
     *
     * @return a new session id
     */
    public static String newSessionId() {
        return UUID.randomUUID().toString().replace("-", "").toUpperCase();
    }

    /**
     * Checks that a client-supplied identifier has the shape of one this server generates.
     *
     * @param sessionId the identifier to check
     * @return true if it is well formed
     */
    public static boolean isValidSessionId(String sessionId) {
        return sessionId != null && SESSION_ID_PATTERN.matcher(sessionId).matches();
    }

    /**
     * Moves a session to a new, server-generated identifier, carrying its attributes over and
     * deleting the old one. Call it whenever the privilege level changes (for example on login)
     * so that an identifier known to an attacker becomes useless.
     *
     * @param oldSessionId the current identifier
     * @return the new session
     */
    public Session regenerateSession(String oldSessionId) {
        Session old = oldSessionId == null ? null : this.repository.findById(oldSessionId);
        Session fresh = this.repository.create(newSessionId());
        if (old != null) {
            old.getAttributes().forEach(fresh::setAttribute);
            this.repository.delete(oldSessionId);
        }
        return fresh;
    }

    public Session getSession(String sessionId) {
        return this.repository.findById(sessionId);
    }

    public Session getSession(String sessionId, boolean generate) {
        Session session = this.repository.findById(sessionId);
        if (session == null && generate) {
            session = this.repository.create(sessionId);
        }
        return session;
    }

    public void removeSession(String sessionId) {
        this.repository.delete(sessionId);
    }

    @Override
    public void addListener(SessionListener listener) {
        this.listeners.add(listener);
    }

    /**
     * Removes a listener added with {@link #addListener}.
     *
     * @param listener the listener to remove
     */
    public void removeListener(SessionListener listener) {
        this.listeners.remove(listener);
    }

    static final class SingletonHolder {
        static final SessionManager manager = new SessionManager();
    }
}
