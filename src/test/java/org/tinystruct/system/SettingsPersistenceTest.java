package org.tinystruct.system;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tinystruct.AbstractApplication;

import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class SettingsPersistenceTest {

    public static class App extends AbstractApplication {
        @Override
        public void init() {
        }

        @Override
        public String version() {
            return "1.0";
        }
    }

    @Test
    void setAndStartupDoNotRewriteTheConfigurationFile() throws Exception {
        URL resource = Settings.class.getClassLoader().getResource("application.properties");
        assertNotNull(resource);
        Path file = Paths.get(resource.toURI());
        byte[] before = Files.readAllBytes(file);
        long modified = Files.getLastModifiedTime(file).toMillis();

        Settings settings = new Settings();
        settings.set("settings.persistence.test", "in-memory");
        // setConfiguration used to write clsid, default.language and more to disk.
        new App().setConfiguration(settings);
        settings.remove("settings.persistence.test");

        assertArrayEquals(before, Files.readAllBytes(file), "application.properties must not change");
        assertEquals(modified, Files.getLastModifiedTime(file).toMillis());
    }

    @Test
    void valuesAreSharedPerFileAndIsolatedAcrossFiles() {
        Settings first = new Settings("isolation-a.properties");
        first.set("isolation.key", "a");

        assertEquals("a", new Settings("isolation-a.properties").get("isolation.key"), "same file shares values");
        assertEquals("", new Settings("isolation-b.properties").get("isolation.key"), "other files must not see it");
        assertEquals("", new Settings().get("isolation.key"), "the default file must not see it");
    }

    @Test
    void storeWritesThroughATemporaryFileAndLeavesNoLeftovers(@TempDir Path dir) throws Exception {
        Path target = dir.resolve("app.properties");
        Files.writeString(target, "old=1\n");

        Properties properties = new Properties();
        properties.setProperty("new", "2");
        Settings.store(properties, target);

        Properties reloaded = new Properties();
        try (java.io.Reader reader = Files.newBufferedReader(target)) {
            reloaded.load(reader);
        }
        assertEquals("2", reloaded.getProperty("new"));
        assertNull(reloaded.getProperty("old"));
        try (java.util.stream.Stream<Path> files = Files.list(dir)) {
            assertEquals(1, files.count(), "temporary file must be removed");
        }
    }
}