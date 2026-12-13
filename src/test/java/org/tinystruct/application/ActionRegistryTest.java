package org.tinystruct.application;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tinystruct.AbstractApplication;
import org.tinystruct.system.ApplicationManager;

import static org.junit.jupiter.api.Assertions.*;

public class ActionRegistryTest {

    private ActionRegistry registry;
    private TestApp app;

    @BeforeEach
    public void setUp() {
        registry = ActionRegistry.getInstance();
        app = new TestApp();
        app.setTemplateRequired(false);
        // Register actions for testing
        registry.set(app, "api/children/{id}/subjects", "getSubjects");
        registry.set(app, "api/users", "lookupUsers"); // Changed name to avoid conflicts if any
        registry.set(app, "say", "say");
    }

    @AfterEach
    public void tearDown() {
        // ActionRegistry is a JVM-wide singleton that never replaces an existing route. TestApp has
        // no configuration, so leaving its "say" and "api/users" routes behind makes later tests in
        // the same JVM (e.g. HttpServerHttpModeTest hitting "/" or "api/users") resolve to this
        // unconfigured app and fail with an NPE on the null config.
        ApplicationManager.uninstall(app);
    }

    @Test
    public void testPlaceholderAction() {
        Action action = registry.getAction("api/children/123/subjects");
        assertNotNull(action, "Action for api/children/123/subjects should not be null");
        assertEquals("getSubjects", action.getMethod());
    }

    @Test
    public void testLegacyActionMatching0() {
        // This should still work as before (appending parameter)
        Action action = registry.getAction("say/Praise the Lord!");
        assertNotNull(action, "Action for `say/Praise the Lord!` should not be null");
        assertEquals("say", action.getMethod());
    }

    @Test
    public void testLegacyActionMatching() {
        // This should still work as before (appending parameter)
        Action action = registry.getAction("api/users/456");
        assertNotNull(action, "Action for api/users/456 should not be null");
        assertEquals("lookupUsers", action.getMethod());
    }

    @Test
    public void testPlaceholderWithMultipleParameters() {
        registry.set(app, "api/{category}/{id}/details", "getDetails");
        Action action = registry.getAction("api/books/789/details");
        assertNotNull(action);
        assertEquals("getDetails", action.getMethod());
    }

    @Test
    public void testManualRegexPath() {
        // Original behavior allowed users to put regex directly in the path
        registry.set(app, "api/v\\d+/users", "lookupUsers");
        Action action = registry.getAction("api/v1/users/123");
        assertNotNull(action, "Manual regex api/v\\d+/users should still work");
        assertEquals("lookupUsers", action.getMethod());
    }

    /**
     * Verifies the static literal path and single-integer-suffix fast paths in ActionRegistry
     * (including leading/trailing slash handling, negative integers, and non-numeric rejection).
     */
    @Test
    public void testStaticAndIntSuffixFastPaths() throws Exception {
        registry.set(app, "static-route", "staticRoute");
        Action staticAction = registry.getAction("static-route");
        assertNotNull(staticAction);
        assertEquals("ok", staticAction.execute());
        // Leading and trailing slashes still resolve
        assertNotNull(registry.getAction("/static-route"));
        assertNotNull(registry.getAction("static-route/"));

        // Int suffix fast path: positive, negative, and non-numeric rejection
        Action pos = registry.getAction("api/users/42");
        assertNotNull(pos);
        assertEquals("user 42", pos.execute());

        Action neg = registry.getAction("api/users/-7");
        assertNotNull(neg);
        assertEquals("user -7", neg.execute());

        assertNull(registry.getAction("api/users/notanumber"));
    }

    /**
     * getAction hands out copies, so changing the returned Action never changes the shared route,
     * and setPathRule keeps the compiled pattern and the fast paths in step with the new rule.
     */
    @Test
    public void testReturnedActionIsACopyAndSetPathRuleRecomputes() {
        registry.set(app, "static-route", "staticRoute");
        Action first = registry.getAction("static-route");
        Action second = registry.getAction("static-route");
        assertNotNull(first);
        assertNotSame(first, second);

        first.setPathRule("^/?other-route$");
        assertTrue(first.matchesStaticPath("other-route"));
        assertFalse(first.matchesStaticPath("static-route"));
        assertTrue(first.getPattern().matcher("/other-route").matches());

        first.setPathRule("^/?other-route/(-?\\d+)$");
        assertFalse(first.isStaticPath());
        assertEquals("5", first.matchIntSuffix("other-route/5"));

        // The registered route is unchanged.
        assertNotNull(registry.getAction("static-route"));
        assertTrue(registry.getAction("static-route").matchesStaticPath("static-route"));
    }

    @Test
    public void testConcurrentRegistrationAndDispatch() throws Exception {
        // Registration while requests are being dispatched used to race on a plain ArrayList.
        int threads = 8;
        int perThread = 50;
        String group = "concurrent" + System.nanoTime();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads + 2);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                final int id = t;
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        registry.set(app, group + "/t" + id + "/p" + i, "lookupUsers");
                    }
                    return null;
                }));
            }
            for (int r = 0; r < 2; r++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    while (!done.get()) {
                        registry.getAction(group + "/t0/p0/1"); // must never throw while lists change
                    }
                    return null;
                }));
            }
            start.countDown();
            for (int i = 0; i < threads; i++) {
                futures.get(i).get(30, java.util.concurrent.TimeUnit.SECONDS);
            }
            done.set(true);
            for (java.util.concurrent.Future<?> f : futures) {
                f.get(30, java.util.concurrent.TimeUnit.SECONDS);
            }
        } finally {
            done.set(true);
            pool.shutdownNow();
        }

        // Every registration landed; none was lost to a racing put.
        for (int t = 0; t < threads; t++) {
            for (int i = 0; i < perThread; i++) {
                assertNotNull(registry.getAction(group + "/t" + t + "/p" + i + "/7"),
                        "missing " + group + "/t" + t + "/p" + i);
            }
        }
    }
    public static class TestApp extends AbstractApplication {
        @Override
        public void init() {
        }

        @org.tinystruct.system.annotation.Action(value = "api/children/{id}/subjects", arguments = {
                @org.tinystruct.system.annotation.Argument(key = "id", description = "id")})
        public String getSubjects(int id) {
            return "subjects for " + id;
        }

        @org.tinystruct.system.annotation.Action(value = "api/users", arguments = {
                @org.tinystruct.system.annotation.Argument(key = "id", description = "id")})
        public String lookupUsers(int id) {
            return "user " + id;
        }

        @org.tinystruct.system.annotation.Action(value = "api/{category}/{id}/details", arguments = {
                @org.tinystruct.system.annotation.Argument(key = "category", description = "category"),
                @org.tinystruct.system.annotation.Argument(key = "id", description = "id")
        })
        public String getDetails(String category, int id) {
            return category + ":" + id;
        }

        @org.tinystruct.system.annotation.Action("say")
        public void say(String name) {
            System.out.println("Hello, " + name);
        }

        @org.tinystruct.system.annotation.Action("static-route")
        public String staticRoute() {
            return "ok";
        }

        @Override
        public String version() {
            return "1.0";
        }
    }
}
