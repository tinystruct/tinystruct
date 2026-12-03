package org.tinystruct.http;

public interface Session {
    String getId();
    void setAttribute(String key, Object value);
    Object getAttribute(String key);
    void removeAttribute(String key);

    boolean isExpired();

    /**
     * Returns a copy of the session attributes, used to carry them over when the session
     * identifier is regenerated. Implementations that cannot enumerate their attributes may
     * keep the default, which returns an empty map.
     *
     * @return a snapshot of the attributes
     */
    default java.util.Map<String, Object> getAttributes() {
        return java.util.Collections.emptyMap();
    }
}
