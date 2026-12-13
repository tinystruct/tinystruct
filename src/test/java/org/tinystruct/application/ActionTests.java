package org.tinystruct.application;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tinystruct.AbstractApplication;
import org.tinystruct.Application;
import org.tinystruct.ApplicationException;
import org.tinystruct.ApplicationRuntimeException;
import org.tinystruct.system.ApplicationManager;
import org.tinystruct.system.Settings;

import java.util.Collection;
import java.util.Date;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ActionTests {
    private static final Logger log = Logger.getLogger(ActionTests.class.getName());

    @AfterAll
    static void done() {
        log.info("Complete all test methods.");
    }

    @BeforeEach
    public void setUp() {
        ApplicationManager.install(new testApp(), new Settings());
    }

    @Test
    public void testAction() throws ApplicationException {
        Collection<Application> list = ApplicationManager.list();
        list.forEach(a -> {
            log.info(a.getName());
        });

        log.info("ApplicationManager.call(\"hi/James\", null) = " + ApplicationManager.call("hi/James", null));

        assertEquals(String.valueOf(ApplicationManager.call("hi", null)), "Hi.");
        assertEquals(String.valueOf(ApplicationManager.call("hi/10", null)), "hi, 10");
        assertEquals(String.valueOf(ApplicationManager.call("hi/James", null)), "Hi, James");
        assertEquals(String.valueOf(ApplicationManager.call("set/2022-12-13 00:00:00", null)), "Tue Dec 13 00:00:00 CST 2022");
    }

    //    @AfterEach
    void tearDown() {
        log.info("@AfterEach - executed after each test method.");
    }

    @Test
    void shouldThrowException() {
        Throwable exception = assertThrows(UnsupportedOperationException.class, () -> {
            throw new UnsupportedOperationException("Not supported");
        });
        assertEquals(exception.getMessage(), "Not supported");
    }

    @Test
    void assertThrowsException() {
        String str = null;
        assertThrows(IllegalArgumentException.class, () -> {
            Integer.valueOf(str);
        });
    }

    /**
     * Regression test: an ApplicationRuntimeException thrown inside an action method (such as a
     * database failure or missing template) must propagate as HTTP 500 carrying the method name
     * and original message, not be misclassified as a 400 argument-conversion failure.
     */
    @Test
    void actionThrowingApplicationRuntimeExceptionReturns500WithMessage() {
        ApplicationException ex = assertThrows(ApplicationException.class,
                () -> ApplicationManager.call("fail-runtime", null));
        assertEquals(500, ex.getStatus());
        assertTrue(ex.getMessage().contains("failRuntime"), "expected method name in message: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("db down"), "expected original message: " + ex.getMessage());
        assertInstanceOf(ApplicationRuntimeException.class, ex.getCause());
    }

    /**
     * Verifies that malformed argument conversion (e.g. an integer overflow for an {@code int}
     * parameter) still maps to HTTP 400 with the generic bad-request message.
     */
    @Test
    void invalidArgumentConversionStillReturns400() {
        ApplicationException ex = assertThrows(ApplicationException.class,
                () -> ApplicationManager.call("hi-int/99999999999999999999", null));
        assertEquals(400, ex.getStatus());
        assertEquals("Bad request: invalid argument.", ex.getMessage());
    }

    private static class testApp extends AbstractApplication {
        @Override
        public void init() {
            this.setTemplateRequired(false);
        }

        @org.tinystruct.system.annotation.Action("hi")
        public String hi() {
            return "Hi.";
        }
        @org.tinystruct.system.annotation.Action("hi")
        public String hi(int a) {
            return "hi, " + a;
        }
        @org.tinystruct.system.annotation.Action("hi")
        public String hi(String name) {
            return "Hi, " + name;
        }

        @org.tinystruct.system.annotation.Action("set")
        public Date set(Date date) {
            return date;
        }

        @org.tinystruct.system.annotation.Action("fail-runtime")
        public String failRuntime() {
            throw new ApplicationRuntimeException("db down");
        }

        @org.tinystruct.system.annotation.Action("hi-int")
        public String hiInt(int a) {
            return "hi, " + a;
        }

        @Override
        public String version() {
            return null;
        }
    }

}
