package org.tinystruct.system.template;

import org.junit.jupiter.api.Test;
import org.tinystruct.AbstractApplication;
import org.tinystruct.ApplicationException;
import org.tinystruct.system.Settings;

import static org.junit.jupiter.api.Assertions.*;

public class DefaultTemplateSecurityTest {

    public static final class MinimalTemplateApp extends AbstractApplication {
        @Override
        public void init() {
            this.setTemplateRequired(false);
        }

        @Override
        public String version() {
            return "1.8.4";
        }
    }

    @Test
    void pureEcmaScriptAndSafeApplicationViewWorkWhileJavaInteropIsBlocked() throws Exception {
        Settings cfg = new Settings();
        String prev = cfg.getProperties().getProperty(DefaultTemplate.JAVASCRIPT_ENABLED_SETTING);
        MinimalTemplateApp app = new MinimalTemplateApp();
        try {
            cfg.remove(DefaultTemplate.JAVASCRIPT_ENABLED_SETTING);
            app.setConfiguration(cfg);

            // Pure JS + safe read-only facade works
            DefaultTemplate safeTpl = new DefaultTemplate(app,
                    "<html><body><span><javascript>self.getName() + ':' + (20 + 22)</javascript></span></body></html>");
            String rendered = safeTpl.parse();
            assertTrue(rendered.contains("MinimalTemplateApp:42"), rendered);

            // Java.type(...) / host class access must fail under --no-java + deny-all ClassFilter
            DefaultTemplate rceAttempt = new DefaultTemplate(app,
                    "<html><body><javascript>Java.type('java.lang.Runtime').getRuntime()</javascript></body></html>");
            assertThrows(ApplicationException.class, rceAttempt::parse,
                    "Nashorn template sandbox must block Java.type() access");

            // Sensitive getConfiguration() must not be exposed on SafeApplicationView
            DefaultTemplate cfgProbe = new DefaultTemplate(app,
                    "<html><body><javascript>typeof self.getConfiguration</javascript></body></html>");
            String probeOut = cfgProbe.parse();
            assertTrue(probeOut.contains("undefined"),
                    "self.getConfiguration must not be exposed to template scripts: " + probeOut);
        } finally {
            org.tinystruct.system.ApplicationManager.uninstall(app);
            if (prev == null) {
                cfg.remove(DefaultTemplate.JAVASCRIPT_ENABLED_SETTING);
            } else {
                cfg.set(DefaultTemplate.JAVASCRIPT_ENABLED_SETTING, prev);
            }
        }
    }

    @Test
    void disablingTemplateJavaScriptSkipsExecutionAndStripsTag() throws Exception {
        Settings cfg = new Settings();
        String prev = cfg.getProperties().getProperty(DefaultTemplate.JAVASCRIPT_ENABLED_SETTING);
        MinimalTemplateApp app = new MinimalTemplateApp();
        try {
            cfg.set(DefaultTemplate.JAVASCRIPT_ENABLED_SETTING, "false");
            app.setConfiguration(cfg);

            DefaultTemplate tpl = new DefaultTemplate(app,
                    "<html><body><p>ok</p><javascript>throw new Error('should-not-run');</javascript></body></html>");
            String out = tpl.parse();
            assertTrue(out.contains("ok"), out);
            assertFalse(out.contains("should-not-run"),
                    "Disabled <javascript> blocks must be stripped rather than executed or leaked: " + out);
        } finally {
            org.tinystruct.system.ApplicationManager.uninstall(app);
            if (prev == null) {
                cfg.remove(DefaultTemplate.JAVASCRIPT_ENABLED_SETTING);
            } else {
                cfg.set(DefaultTemplate.JAVASCRIPT_ENABLED_SETTING, prev);
            }
        }
    }
}
