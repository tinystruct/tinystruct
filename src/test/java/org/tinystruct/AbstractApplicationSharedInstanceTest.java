package org.tinystruct;

import org.junit.jupiter.api.Test;
import org.tinystruct.application.Context;
import org.tinystruct.system.Settings;

import static org.junit.jupiter.api.Assertions.*;

public class AbstractApplicationSharedInstanceTest {

    // Public: ActionRegistry looks up the inherited @Action methods through a MethodHandle.
    public static class StatelessApp extends AbstractApplication {
        private final boolean shared;

        StatelessApp(boolean shared) {
            this.shared = shared;
        }

        @Override
        public void init() {
            this.setTemplateRequired(false);
            this.setSharedInstance(shared);
        }

        @Override
        public String version() {
            return "1.0";
        }
    }

    private static Context context(String id) {
        ApplicationContext context = new ApplicationContext();
        context.setId(id);
        return context;
    }

    @Test
    public void statelessAppGetsAPerSessionCloneByDefault() {
        StatelessApp app = new StatelessApp(false);
        app.setConfiguration(new Settings());
        Context context = context("shared-instance-test-default-" + System.nanoTime());

        app.init(context);
        Application instance = app.getInstance(context);
        assertNotNull(instance);
        assertNotSame(app, instance, "without opting in, each session keeps its own instance");
    }

    @Test
    public void statelessAppRunsOnItselfWhenItOptsIn() {
        StatelessApp app = new StatelessApp(true);
        app.setConfiguration(new Settings());
        Context context = context("shared-instance-test-opt-in-" + System.nanoTime());

        app.init(context);
        assertSame(app, app.getInstance(context));
        assertSame(context, app.getContext());
    }

    @Test
    public void templateAppIgnoresSharedInstance() {
        StatelessApp app = new StatelessApp(true);
        app.setConfiguration(new Settings());
        app.setTemplateRequired(true);
        Context context = context("shared-instance-test-template-" + System.nanoTime());

        app.init(context);
        assertNotSame(app, app.getInstance(context));
    }
}
