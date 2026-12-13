package org.tinystruct;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

public class ApplicationContextTest {

    private static ApplicationContext lazyContext(AtomicInteger calls) {
        ApplicationContext context = new ApplicationContext();
        context.setIdSupplier(() -> "id-" + calls.incrementAndGet());
        return context;
    }

    @Test
    public void supplierIsNotCalledUntilTheIdIsRead() {
        AtomicInteger calls = new AtomicInteger();
        ApplicationContext context = lazyContext(calls);
        context.setAttribute("other", "x");
        assertEquals("x", context.getAttribute("other"));
        assertEquals(0, calls.get());

        assertEquals("id-1", context.getId());
        assertEquals("id-1", context.getId());
        assertEquals(1, calls.get(), "the supplier runs at most once");
    }

    @Test
    public void mapOperationsSeeThePendingId() {
        AtomicInteger calls = new AtomicInteger();
        assertEquals("id-1", lazyContext(calls).get("Id"));
        assertTrue(lazyContext(calls).containsKey("Id"));
        assertTrue(lazyContext(calls).keySet().contains("Id"));
        assertEquals(1, lazyContext(calls).size());
        assertFalse(lazyContext(calls).isEmpty());
        assertTrue(lazyContext(calls).toString().contains("Id=id-"));
    }

    @Test
    public void cloneKeepsTheSameId() {
        AtomicInteger calls = new AtomicInteger();
        ApplicationContext context = lazyContext(calls);
        ApplicationContext copy = (ApplicationContext) context.clone();
        assertEquals(context.getId(), copy.getId());
        assertEquals(1, calls.get());
    }

    @Test
    public void explicitIdOrRemovalDropsTheSupplier() {
        AtomicInteger calls = new AtomicInteger();
        ApplicationContext set = lazyContext(calls);
        set.setId("explicit");
        assertEquals("explicit", set.getId());

        ApplicationContext put = lazyContext(calls);
        put.put("Id", "put");
        assertEquals("put", put.getId());

        ApplicationContext removed = lazyContext(calls);
        removed.remove("Id");
        assertEquals("", removed.getId());

        assertEquals(0, calls.get());
    }
}
