package org.tinystruct.application;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tinystruct.AbstractApplication;
import org.tinystruct.ApplicationContext;
import org.tinystruct.system.ApplicationManager;
import org.tinystruct.system.Settings;
import org.tinystruct.system.annotation.Action.Mode;
import org.tinystruct.system.util.ServerExecutorFactory;

import java.lang.reflect.Method;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

public class ActionAsyncTest {

    private AsyncTestApp app;

    @BeforeEach
    public void setUp() {
        app = new AsyncTestApp();
        ApplicationManager.install(app, new Settings());
    }

    @AfterEach
    public void tearDown() {
        ApplicationManager.uninstall(app);
    }

    @Test
    public void testAnnotatedAsyncFlagAndCopyPreservation() {
        ActionRegistry registry = ActionRegistry.getInstance();
        Action syncAction = registry.getAction("async-test/sync", Mode.HTTP_GET);
        Action asyncAction = registry.getAction("async-test/delay/42", Mode.HTTP_GET);

        assertNotNull(syncAction);
        assertNotNull(asyncAction);
        assertFalse(syncAction.isAsync(), "Default @Action should have isAsync() == false");
        assertTrue(asyncAction.isAsync(), "@Action(isAsync = true) should propagate through ActionRegistry copy constructor");

        assertFalse(ApplicationManager.isAsync("async-test/sync", Mode.HTTP_GET));
        assertTrue(ApplicationManager.isAsync("async-test/delay/42", Mode.HTTP_GET));
        assertEquals("42", assertDoesNotThrow(() -> ApplicationManager.execute(asyncAction, "async-test/delay/42", new ApplicationContext(), Mode.HTTP_GET)));
    }

    @Test
    public void testProgrammaticRegistrationWithAsyncFlag() throws Exception {
        ActionRegistry registry = ActionRegistry.getInstance();
        Method method = AsyncTestApp.class.getMethod("programmaticSyncMethod");
        registry.set(app, "async-test/programmatic", method, Mode.HTTP_GET, true);

        Action action = registry.getAction("async-test/programmatic", Mode.HTTP_GET);
        assertNotNull(action);
        assertTrue(action.isAsync());
    }

    @Test
    public void testServerExecutorFactoryVirtualThreadsSetting() throws Exception {
        Settings disabled = new Settings();
        disabled.set(ServerExecutorFactory.VIRTUAL_THREADS_KEY, "false");
        assertFalse(ServerExecutorFactory.isVirtualThreadsEnabled(disabled));

        ExecutorService platformExec = ServerExecutorFactory.createServerExecutor(disabled, 4, "test-platform-", false);
        try {
            Future<String> res = platformExec.submit(() -> Thread.currentThread().getName());
            assertTrue(res.get(5, TimeUnit.SECONDS).startsWith("test-platform-"));
        } finally {
            ServerExecutorFactory.shutdownQuietly(platformExec, 2);
        }

        Settings enabled = new Settings();
        enabled.set(ServerExecutorFactory.VIRTUAL_THREADS_KEY, "true");
        assertTrue(ServerExecutorFactory.isVirtualThreadsEnabled(enabled));

        // Works on Java 21+ (virtual threads) and falls back cleanly to platform threads on Java 17.
        ExecutorService exec = ServerExecutorFactory.createServerExecutor(enabled, 2, "test-fallback-", false);
        try {
            assertNotNull(exec);
            Future<String> res = exec.submit(() -> "ok");
            assertEquals("ok", res.get(5, TimeUnit.SECONDS));
        } finally {
            ServerExecutorFactory.shutdownQuietly(exec, 2);
        }
    }

    public static class AsyncTestApp extends AbstractApplication {
        @Override
        public void init() {
            this.setTemplateRequired(false);
        }

        @Override
        public String version() {
            return "1.0";
        }

        @org.tinystruct.system.annotation.Action(value = "async-test/sync")
        public String syncEndpoint() {
            return "sync";
        }

        @org.tinystruct.system.annotation.Action(value = "async-test/delay", isAsync = true)
        public String delayEndpoint(int ms) {
            return Integer.toString(ms);
        }

        public String programmaticSyncMethod() {
            return "programmatic";
        }
    }
}
