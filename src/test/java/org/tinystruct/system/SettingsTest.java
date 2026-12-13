package org.tinystruct.system;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SettingsTest {
    @Test
    void testConstructor() throws Exception {
        Path tempFile = Files.createTempFile("foo.properties", ".properties");
        Settings settings = new Settings(tempFile.toString());
        settings.set("util", "");
        settings.set("ApplicationManagerTest.class", "");
        settings.saveProperties();
        Properties props = settings.getProperties();
        assertEquals("", props.getProperty("util"));
        assertEquals("", props.getProperty("ApplicationManagerTest.class"));
        Files.deleteIfExists(tempFile);
    }

    @Test
    void testUpdate() throws IOException {
        // TODO: This test is incomplete.
        //   Reason: No meaningful assertions found.
        //   Diffblue Cover was unable to create an assertion.
        //   Make sure that fields modified by update()
        //   have package-private, protected, or public getters.
        //   See https://diff.blue/R004 to resolve this issue.

        (new Settings("foo.properties")).saveProperties();
    }

    @Test
    void testVersionTracksEveryInMemoryChange() {
        Settings settings = new Settings("foo.properties");
        String key = "SettingsTest.version." + System.nanoTime();
        try {
            long v0 = Settings.version();
            settings.set(key, "1");
            long v1 = Settings.version();
            assertTrue(v1 > v0, "set() must change the version");

            // Changes made straight on the shared Properties must be seen too.
            settings.getProperties().setProperty(key, "2");
            long v2 = Settings.version();
            assertTrue(v2 > v1, "getProperties().setProperty() must change the version");
            assertEquals("2", settings.get(key));

            settings.getProperties().remove(key);
            assertTrue(Settings.version() > v2, "getProperties().remove() must change the version");
        } finally {
            settings.remove(key);
        }
    }

    @Test
    void testIsEmpty() {
        assertFalse((new Settings("foo.properties")).isEmpty());
    }

    @Test
    void testGet() {
        assertEquals("", (new Settings("foo.properties")).get("Property"));
    }

    @Test
    void testSet() {
        // TODO: This test is incomplete.
        //   Reason: No meaningful assertions found.
        //   Diffblue Cover was unable to create an assertion.
        //   Make sure that fields modified by set(String, String)
        //   have package-private, protected, or public getters.
        //   See https://diff.blue/R004 to resolve this issue.

        (new Settings("foo.properties")).set("Key", "42");
    }

    @Test
    void testRemove() {
        // TODO: This test is incomplete.
        //   Reason: No meaningful assertions found.
        //   Diffblue Cover was unable to create an assertion.
        //   Make sure that fields modified by remove(String)
        //   have package-private, protected, or public getters.
        //   See https://diff.blue/R004 to resolve this issue.

        (new Settings("foo.properties")).remove("Key");
    }
}

