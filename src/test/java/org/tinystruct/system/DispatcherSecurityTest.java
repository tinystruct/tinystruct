package org.tinystruct.system;

import org.junit.jupiter.api.Test;
import org.tinystruct.AbstractApplication;
import org.tinystruct.ApplicationContext;
import org.tinystruct.ApplicationException;
import org.tinystruct.system.annotation.Action;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.rmi.RemoteException;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class DispatcherSecurityTest {

    public static class ThreadLocalProbeApp extends AbstractApplication {
        @Override
        public void init() {
            this.setTemplateRequired(false);
        }

        @Action("p1/probe-nonvoid")
        public String nonVoidAction() {
            assertNotNull(getContext(), "Context must be available during action execution");
            return "ok:" + getContext().getAttribute("marker");
        }

        @Action("p1/probe-nested")
        public String outerAction() throws ApplicationException {
            Object markerBefore = getContext().getAttribute("marker");
            ApplicationContext innerCtx = new ApplicationContext();
            innerCtx.setAttribute("marker", "inner");
            Object innerRes = ApplicationManager.call("p1/probe-nonvoid", innerCtx, Action.Mode.DEFAULT);
            // Outer context must still be intact after inner call finishes
            assertEquals(markerBefore, getContext().getAttribute("marker"));
            return markerBefore + "->" + innerRes;
        }

        @Action("p1/probe-fail")
        public String failingAction() throws ApplicationException {
            throw new ApplicationException("boom", 500);
        }
    }

    @Test
    void guardedRemoteDispatcherEnforcesTokenBlocksDangerousCommandsAndPinsCliMode() throws Exception {
        Dispatcher delegate = new Dispatcher();
        Settings cfg = new Settings();
        delegate.setConfiguration(cfg);

        Dispatcher.GuardedRemoteDispatcher guarded =
                new Dispatcher.GuardedRemoteDispatcher(delegate, "rmi-secret-token-999", Set.of());

        // Missing or invalid token -> RemoteException
        ApplicationContext noTokenCtx = new ApplicationContext();
        assertThrows(RemoteException.class, () -> guarded.execute("say/hello", noTokenCtx));

        ApplicationContext wrongTokenCtx = new ApplicationContext();
        wrongTokenCtx.setAttribute("--remote-token", "wrong-token");
        assertThrows(RemoteException.class, () -> guarded.execute("say/hello", wrongTokenCtx));

        // Valid token + dangerous commands -> blocked by default
        for (String dangerous : new String[]{
                "exec", "/exec", "sql-execute", "install", "set", "update", "download", "generateKeyPair",
                "sql-query", "generate", "maven-wrapper", "agents", "open", "--settings", "some/imported-action"
        }) {
            ApplicationContext authCtx = new ApplicationContext();
            authCtx.setAttribute("--remote-token", "rmi-secret-token-999");
            authCtx.setAttribute("--shell-command", "whoami");
            assertThrows(RemoteException.class, () -> guarded.execute(dangerous, authCtx),
                    "Dangerous command must be blocked over RMI by default: " + dangerous);
        }

        // Remote install() blocked by default even with matching token
        Settings remoteCfg = new Settings();
        assertThrows(RemoteException.class, () -> guarded.install(remoteCfg, List.of(Dispatcher.class.getName())));
    }

    @Test
    @SuppressWarnings("deprecation")
    void endToEndRmiStubWithFilterAcceptsAuthenticatedCallsAndProtectsServerSettings() throws Exception {
        Dispatcher delegate = new Dispatcher();
        Settings serverCfg = new Settings();
        String prevMarker = serverCfg.getProperties().getProperty("test.server.sentinel");
        serverCfg.set("test.server.sentinel", "keep-me");
        ApplicationManager.install(delegate, serverCfg);

        String prevRmiHost = System.getProperty("java.rmi.server.hostname");
        System.setProperty("java.rmi.server.hostname", "127.0.0.1");

        Dispatcher.BoundServerSocketFactory loopFactory =
                new Dispatcher.BoundServerSocketFactory(InetAddress.getByName("127.0.0.1"));
        Dispatcher.GuardedRemoteDispatcher guarded =
                new Dispatcher.GuardedRemoteDispatcher(delegate, "live-rmi-token-42", Set.of("say", "install"));

        RemoteDispatcher stub = (RemoteDispatcher) java.rmi.server.UnicastRemoteObject.exportObject(
                guarded, 0, null, loopFactory, Dispatcher.RMI_INPUT_FILTER);
        try {
            // 1) Over-the-wire RMI execute() with ApplicationContext passes JEP 290 filter & token check
            ApplicationContext ctx = new ApplicationContext();
            ctx.setAttribute("--remote-token", "live-rmi-token-42");
            assertEquals("pong", stub.execute("say/pong", ctx));

            // 2) Over-the-wire RMI install() with RemoteInstallCredentials (--remote-token CLI path)
            Dispatcher.RemoteInstallCredentials creds = new Dispatcher.RemoteInstallCredentials("live-rmi-token-42");
            assertDoesNotThrow(() -> stub.install(creds, List.of()));

            // 3) Over-the-wire RMI install() with a full Settings object passes JEP 290 filter AND
            // does NOT overwrite server settings with client-supplied properties
            Settings clientSettings = new Settings("rmi-client-test.properties");
            clientSettings.set("dispatcher.remote.token", "live-rmi-token-42");
            clientSettings.set("test.server.sentinel", "poisoned-by-client");
            assertDoesNotThrow(() -> stub.install(clientSettings, List.of()));
            assertEquals("keep-me", ApplicationManager.getConfiguration().get("test.server.sentinel"),
                    "Remote install() must never overwrite server configuration with client Settings");
        } finally {
            java.rmi.server.UnicastRemoteObject.unexportObject(guarded, true);
            if (prevRmiHost == null) {
                System.clearProperty("java.rmi.server.hostname");
            } else {
                System.setProperty("java.rmi.server.hostname", prevRmiHost);
            }
            if (prevMarker == null) {
                serverCfg.remove("test.server.sentinel");
            } else {
                serverCfg.set("test.server.sentinel", prevMarker);
            }
        }
    }

    @Test
    void remoteCommandsAreAllowListed() {
        // Only "say" (and a call without a command) is open by default; everything else must be listed.
        assertTrue(Dispatcher.GuardedRemoteDispatcher.isCommandPermitted("say/hello", Set.of()));
        assertTrue(Dispatcher.GuardedRemoteDispatcher.isCommandPermitted(null, Set.of()));
        assertFalse(Dispatcher.GuardedRemoteDispatcher.isCommandPermitted("sql-query", Set.of()));
        assertFalse(Dispatcher.GuardedRemoteDispatcher.isCommandPermitted("app/report", Set.of()));
        assertTrue(Dispatcher.GuardedRemoteDispatcher.isCommandPermitted("app/report", Set.of("app")));
        assertTrue(Dispatcher.GuardedRemoteDispatcher.isCommandPermitted("app/report", Set.of("app/report")));
    }

    @Test
    void boundServerSocketFactoryBindsLoopbackOnly() throws Exception {
        Dispatcher.BoundServerSocketFactory factory =
                new Dispatcher.BoundServerSocketFactory(InetAddress.getByName("127.0.0.1"));
        try (ServerSocket ss = factory.createServerSocket(0)) {
            assertTrue(ss.getInetAddress().isLoopbackAddress(),
                    "Default RMI server socket factory must bind only to loopback");
        }
    }

    @Test
    void versionValidationRejectsShellMetacharactersAndTraversal() {
        assertEquals("1.8.4", Dispatcher.validateVersionString("1.8.4"));
        assertEquals("1.9.0-RC1", Dispatcher.validateVersionString("1.9.0-RC1"));
        assertEquals("1.8.5", Dispatcher.extractAndValidateVersion("<metadata><versioning><latest>1.8.5</latest></versioning></metadata>"));

        for (String malicious : new String[]{
                "",
                "1.8.4; calc.exe",
                "1.8.4 && curl evil",
                "1.8.4`id`",
                "$(whoami)",
                "../../evil",
                "1.8..4"
        }) {
            assertThrows(IllegalArgumentException.class, () -> Dispatcher.validateVersionString(malicious),
                    "Malicious version string must be rejected: " + malicious);
        }
    }

    @Test
    void applicationManagerClearsThreadLocalContextAfterNonVoidAndFailingActions() throws Exception {
        ThreadLocalProbeApp app = new ThreadLocalProbeApp();
        Settings settings = new Settings();
        ApplicationManager.install(app, settings);
        try {
            app.destroy();
            assertNull(app.getContext());

            // Non-void action cleans up threadLocalContext on return
            ApplicationContext ctx = new ApplicationContext();
            ctx.setAttribute("marker", "req-1");
            Object out = ApplicationManager.call("p1/probe-nonvoid", ctx, Action.Mode.DEFAULT);
            assertEquals("ok:req-1", out);
            assertNull(app.getContext(), "Worker thread must not retain Context after non-void action completes");

            // Nested call preserves outer context during outer execution and clears at top-level exit
            ApplicationContext outerCtx = new ApplicationContext();
            outerCtx.setAttribute("marker", "outer");
            Object nestedOut = ApplicationManager.call("p1/probe-nested", outerCtx, Action.Mode.DEFAULT);
            assertEquals("outer->ok:inner", nestedOut);
            assertNull(app.getContext(), "Worker thread must not retain Context after nested call completes");

            // Failing action also cleans up threadLocalContext in finally
            ApplicationContext failCtx = new ApplicationContext();
            assertThrows(ApplicationException.class,
                    () -> ApplicationManager.call("p1/probe-fail", failCtx, Action.Mode.DEFAULT));
            assertNull(app.getContext(), "Worker thread must not retain Context after action throws");
        } finally {
            ApplicationManager.uninstall(app);
        }
    }
}
