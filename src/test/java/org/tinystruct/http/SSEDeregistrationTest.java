package org.tinystruct.http;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;

import static org.junit.jupiter.api.Assertions.*;

class SSEDeregistrationTest {

    private static Response<?, ?> fakeResponse() {
        return (Response<?, ?>) Proxy.newProxyInstance(Response.class.getClassLoader(),
                new Class<?>[]{Response.class}, (proxy, method, args) -> {
                    Class<?> type = method.getReturnType();
                    if (type == boolean.class) return false;
                    if (type == int.class) return 0;
                    if (type == long.class) return 0L;
                    return null;
                });
    }

    @Test
    void clientIsDeregisteredWhenItsStreamEnds() throws Exception {
        SSEPushManager manager = SSEPushManager.getInstance();
        String id = "TESTCLIENT" + System.nanoTime();

        Object registration = manager.register(id, fakeResponse());
        assertTrue(registration instanceof SSEClient);
        assertTrue(manager.getClientIds().stream().anyMatch(k -> k.endsWith(id)));
        assertTrue(manager.getConnectionStats().keySet().stream().anyMatch(k -> k.endsWith(id)));

        ((SSEClient) registration).close();

        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline
                && manager.getClientIds().stream().anyMatch(k -> k.endsWith(id))) {
            Thread.sleep(50);
        }
        assertTrue(manager.getClientIds().stream().noneMatch(k -> k.endsWith(id)), "client must deregister itself");
        assertTrue(manager.getConnectionStats().keySet().stream().noneMatch(k -> k.endsWith(id)),
                "registration time must be cleaned up too");
    }
}
