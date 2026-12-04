package org.tinystruct.application;

import org.junit.jupiter.api.Test;
import org.tinystruct.Application;

import java.lang.reflect.Proxy;

import static org.junit.jupiter.api.Assertions.*;

class ContainerTest {

    private static Application stub() {
        return (Application) Proxy.newProxyInstance(Application.class.getClassLoader(),
                new Class<?>[]{Application.class}, (proxy, method, args) -> null);
    }

    @Test
    void evictsLeastRecentlyUsedBeyondCapacity() {
        Container container = new Container(3);
        container.put("a", stub());
        container.put("b", stub());
        container.put("c", stub());
        container.get("a"); // "b" is now the least recently used
        container.put("d", stub());

        assertEquals(3, container.size());
        assertFalse(container.containsKey("b"));
        assertTrue(container.containsKey("a"));
        assertTrue(container.containsKey("c"));
        assertTrue(container.containsKey("d"));
    }

    @Test
    void sizeStaysBoundedUnderManyKeys() {
        Container container = new Container(100);
        for (int i = 0; i < 10_000; i++) {
            container.put("session" + i + "en_US/app", stub());
        }
        assertEquals(100, container.size());
    }

    @Test
    void removeContextDropsAllClonesOfThatSession() {
        Container container = new Container(10);
        container.put("S1en_US/app1", stub());
        container.put("S1zh_CN/app2", stub());
        container.put("S2en_US/app1", stub());

        container.removeContext("S1");

        assertEquals(1, container.size());
        assertTrue(container.containsKey("S2en_US/app1"));
    }
}
