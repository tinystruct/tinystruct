package org.tinystruct.application;

import org.junit.jupiter.api.Test;
import org.tinystruct.system.template.variable.StringVariable;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class VariablesIsolationTest {

    @Test
    void valueSetByOneRequestIsNotVisibleToNextRequestOnSameThread() throws Exception {
        ExecutorService single = Executors.newSingleThreadExecutor();
        try {
            // Request A sets a value and, like HttpServer.handle, clears on completion.
            single.submit(() -> {
                Variables.clear();
                try {
                    Variables.getInstance("en_US").setVariable(new StringVariable("email", "a@example.com"), true);
                    assertNotNull(Variables.getInstance("en_US").getVariable("email"));
                } finally {
                    Variables.clear();
                }
            }).get();

            // Request B on the same worker thread must not see A's value.
            single.submit(() -> {
                Variables.clear();
                try {
                    assertNull(Variables.getInstance("en_US").getVariable("email"));
                } finally {
                    Variables.clear();
                }
            }).get();
        } finally {
            single.shutdownNow();
        }
    }
}
