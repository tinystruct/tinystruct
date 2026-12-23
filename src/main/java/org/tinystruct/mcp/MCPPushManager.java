package org.tinystruct.mcp;

import org.tinystruct.data.component.Builder;
import org.tinystruct.http.SSEPushManager;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * SSE push manager for MCP streams.
 * <p>
 * One user session may hold several conversations, each with its own SSE stream. A stream is
 * registered under {@link #streamKey(String, String)}: the session id alone when the client sent no
 * {@code Mcp-Conversation-Id}, otherwise {@code sessionId + "#" + conversationId}. The key is built
 * per request, so conversations never overwrite each other (the old global
 * {@link #setIdentifier(String) identifier} prefix did).
 */
public class MCPPushManager extends SSEPushManager {
    private static final MCPPushManager instance = new MCPPushManager();

    /** Separator between the session id and the conversation id in a stream key. */
    static final char CONVERSATION_SEPARATOR = '#';

    /** Conversation ids are client input that ends up in keys and headers; UUIDs and similar fit. */
    private static final Pattern VALID_CONVERSATION_ID = Pattern.compile("[A-Za-z0-9._:-]{1,128}");

    private MCPPushManager() {
        super();
    }

    public static MCPPushManager getInstance() {
        return instance;
    }

    /**
     * Whether {@code conversationId} may be used in a stream key: 1 to 128 characters from
     * {@code A-Z a-z 0-9 . _ : -}.
     */
    public static boolean isValidConversationId(String conversationId) {
        return conversationId != null && VALID_CONVERSATION_ID.matcher(conversationId).matches();
    }

    /**
     * The key a conversation's stream is registered under.
     *
     * @param sessionId      the user session id
     * @param conversationId the conversation id, or {@code null}/empty for the session's default stream
     * @return {@code sessionId} alone, or {@code sessionId + "#" + conversationId}
     * @throws IllegalArgumentException if {@code conversationId} is not {@link #isValidConversationId valid}
     */
    public static String streamKey(String sessionId, String conversationId) {
        String session = sessionId != null ? sessionId : "";
        if (conversationId == null || conversationId.isEmpty()) {
            return session;
        }
        if (!isValidConversationId(conversationId)) {
            throw new IllegalArgumentException("Invalid conversation id");
        }
        return session + CONVERSATION_SEPARATOR + conversationId;
    }

    /**
     * Pushes a message to one conversation's stream of a session.
     */
    public void push(String sessionId, String conversationId, Builder message) {
        push(streamKey(sessionId, conversationId), message);
    }

    /**
     * Closes one conversation's stream; the session's other streams stay open.
     */
    public void remove(String sessionId, String conversationId) {
        remove(streamKey(sessionId, conversationId));
    }

    /**
     * Closes every stream of a session: its default stream and those of all its conversations.
     */
    public void removeSession(String sessionId) {
        if (sessionId == null) {
            return;
        }
        String prefix = sessionId + CONVERSATION_SEPARATOR;
        List<String> keys = new ArrayList<>();
        for (String key : getClientIds()) {
            if (key.equals(sessionId) || key.startsWith(prefix)) {
                keys.add(key);
            }
        }
        for (String key : keys) {
            remove(key);
        }
    }
}
