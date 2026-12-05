/*******************************************************************************
 * Copyright  (c) 2013, 2025 James M. ZHOU
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *******************************************************************************/
package org.tinystruct.system;

import org.tinystruct.ApplicationRuntimeException;

import java.io.*;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * Configuration loaded from a properties file on the classpath.
 * <p>
 * All instances for the same file share one in-memory {@link Properties}. {@link #set} and
 * {@link #remove} change memory only; call {@link #saveProperties()} to write the file.
 */
public class Settings implements Configuration<String> {
    private static final long serialVersionUID = 8348657988449703373L;
    private static final String DEFAULT_FILE = "application.properties";
    private final Properties properties;
    private final String file;

    public Settings() {
        this(DEFAULT_FILE);
    }

    public Settings(String file) {
        this.file = file;
        this.properties = SingletonHolder.INSTANCE.getProperties(file);
    }

    public Properties getProperties() {
        return properties;
    }

    @Override
    public String get(String property) {
        String value = properties.getProperty(property);
        if (value == null) return "";
        value = value.trim();
        // Handle environment variables if needed
        if (value.startsWith("$_")) {
            String envName = value.substring(2).toUpperCase();
            return System.getenv(envName) != null ? System.getenv(envName) : "";
        }

        return value.trim();
    }


    /**
     * Sets a property in memory. The file is not written; call {@link #saveProperties()} for that.
     */
    @Override
    public void set(String key, String value) {
        properties.put(key, value);
    }

    /**
     * Removes a property from memory. The file is not written; call {@link #saveProperties()} for that.
     */
    @Override
    public void remove(String key) {
        properties.remove(key);
    }

    @Override
    public Set<String> propertyNames() {
        return properties.stringPropertyNames();
    }

    @Override
    public String getOrDefault(String key, String value) {
        return this.get(key).isEmpty() ? value : this.get(key);
    }

    @Override
    public void setIfAbsent(String key, String value) {
        if (!properties.containsKey(key))
            this.set(key, value);
    }

    public boolean isEmpty() {
        return properties.isEmpty();
    }

    @Override
    public String toString() {
        return properties.toString();
    }

    /**
     * Writes the properties back to the classpath file they were loaded from. Nothing is written
     * when the file is not on the filesystem, for example inside a jar.
     */
    public void saveProperties() {
        URL resource = Settings.class.getClassLoader().getResource(this.file != null ? this.file : DEFAULT_FILE);
        if (null != resource) {
            URI uri;
            try {
                uri = resource.toURI();
            } catch (URISyntaxException e) {
                throw new ApplicationRuntimeException(e.getMessage());
            }

            if ("file".equalsIgnoreCase(uri.getScheme())) {
                try {
                    store(properties, Paths.get(uri));
                } catch (IOException e) {
                    throw new ApplicationRuntimeException("Error saving properties: " + e.getMessage(), e);
                }
            }
        }
    }

    /**
     * Writes {@code properties} to {@code target} through a temporary file in the same directory
     * and a rename, so a crash never leaves a truncated file behind.
     */
    static void store(Properties properties, Path target) throws IOException {
        Path dir = target.toAbsolutePath().getParent();
        Path temp = Files.createTempFile(dir, target.getFileName().toString(), ".tmp");
        try {
            try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(temp))) {
                properties.store(out, "#tinystruct configuration");
            }
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static final class SingletonHolder {
        public static final SingletonHolder INSTANCE = new SingletonHolder();
        // One Properties per file name, loaded once. Different files never share entries.
        private final ConcurrentHashMap<String, Properties> files = new ConcurrentHashMap<>();

        private Properties getProperties(String fileName) {
            return files.computeIfAbsent(fileName, SingletonHolder::load);
        }

        private static Properties load(String fileName) {
            Properties properties = new Properties();
            try (InputStream in = Settings.class.getClassLoader().getResourceAsStream(fileName)) {
                if (in != null) {
                    try (InputStreamReader reader = new InputStreamReader(
                            in, StandardCharsets.UTF_8)) {
                        properties.load(reader);
                    }
                } else {
                    Logger.getLogger(Settings.class.getName()).warning("No settings loaded.");
                }
            } catch (IOException e) {
                throw new ApplicationRuntimeException("Error loading properties: " + e.getMessage(), e);
            }
            return properties;
        }
    }
}
