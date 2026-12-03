package org.tinystruct.http;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class MemorySession implements Session {

    private static final long TTL_MILLIS = 1800000L;

    private final Map<String, Object> storage = new ConcurrentHashMap<>();
    private final String sessionId;
    private volatile long expiry;

    public MemorySession(String sessionId) {
        this.sessionId = sessionId;
        touch();
    }

    private void touch() {
        this.expiry = System.currentTimeMillis() + TTL_MILLIS;
    }

    @Override
    public String getId() {
        return this.sessionId;
    }

    @Override
    public void setAttribute(String key, Object value) {
        touch();
        storage.put(key, value);
    }

    @Override
    public Object getAttribute(String key) {
        touch();
        return storage.get(key);
    }

    @Override
    public void removeAttribute(String key) {
        touch();
        storage.remove(key);
    }

    @Override
    public Map<String, Object> getAttributes() {
        return new HashMap<>(storage);
    }

    @Override
    public boolean isExpired() {
        return System.currentTimeMillis() > expiry;
    }
}
