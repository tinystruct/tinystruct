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
import java.util.concurrent.atomic.AtomicLong;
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
    /**
     * Global monotonic version counter incremented whenever any property is mutated in memory,
     * allowing request-path consumers to cache derived configuration snapshots safely.
     */
    private static final AtomicLong GLOBAL_VERSION = new AtomicLong(1);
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

    /**
     * Resolves a property value with a single trim pass and optional {@code $_ENV} expansion.
     *
     * @param property the property key
     * @return the trimmed property value, or {@code ""} if unset
     */
    @Override
    public String get(String property) {
        String value = properties.getProperty(property);
        if (value == null) return "";
        value = value.trim();
        // Handle environment variables if needed
        if (value.startsWith("$_")) {
            String envName = value.substring(2).toUpperCase();
            String env = System.getenv(envName);
            return env != null ? env : "";
        }

        return value;
    }


    /**
     * Returns a monotonically increasing version number that changes whenever a property of any
     * {@link Settings} file changes in memory, whether through {@link #set}/{@link #remove} or
     * directly on the {@link Properties} returned by {@link #getProperties()}. Callers can use this
     * to cache derived configuration values without missing runtime updates. Removing entries
     * through the {@code keySet()}/{@code entrySet()} views of those properties is not tracked.
     */
    public static long version() {
        return GLOBAL_VERSION.get();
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

    /**
     * Returns the resolved property value with a single {@link #get(String)} lookup,
     * or {@code value} if the resolved string is empty.
     *
     * @param key   the property key
     * @param value fallback default value
     * @return the resolved property value or {@code value}
     */
    @Override
    public String getOrDefault(String key, String value) {
        String resolved = this.get(key);
        return resolved.isEmpty() ? value : resolved;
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

    /**
     * {@link Properties} that increases {@link #GLOBAL_VERSION} on every mutation, so changes made
     * through {@link #getProperties()} are seen by {@link #version()} as well.
     */
    private static final class VersionedProperties extends Properties {
        private static final long serialVersionUID = 1L;

        private static <T> T bump(T result) {
            GLOBAL_VERSION.incrementAndGet();
            return result;
        }

        @Override
        public synchronized Object put(Object key, Object value) {
            return bump(super.put(key, value));
        }

        @Override
        public synchronized void putAll(java.util.Map<?, ?> t) {
            super.putAll(t);
            bump(null);
        }

        @Override
        public synchronized Object putIfAbsent(Object key, Object value) {
            return bump(super.putIfAbsent(key, value));
        }

        @Override
        public synchronized Object remove(Object key) {
            return bump(super.remove(key));
        }

        @Override
        public synchronized boolean remove(Object key, Object value) {
            return bump(super.remove(key, value));
        }

        @Override
        public synchronized void clear() {
            super.clear();
            bump(null);
        }

        @Override
        public synchronized Object replace(Object key, Object value) {
            return bump(super.replace(key, value));
        }

        @Override
        public synchronized boolean replace(Object key, Object oldValue, Object newValue) {
            return bump(super.replace(key, oldValue, newValue));
        }

        @Override
        public synchronized void replaceAll(java.util.function.BiFunction<? super Object, ? super Object, ?> function) {
            super.replaceAll(function);
            bump(null);
        }

        @Override
        public synchronized Object compute(Object key, java.util.function.BiFunction<? super Object, ? super Object, ?> remappingFunction) {
            return bump(super.compute(key, remappingFunction));
        }

        @Override
        public synchronized Object computeIfAbsent(Object key, java.util.function.Function<? super Object, ?> mappingFunction) {
            return bump(super.computeIfAbsent(key, mappingFunction));
        }

        @Override
        public synchronized Object computeIfPresent(Object key, java.util.function.BiFunction<? super Object, ? super Object, ?> remappingFunction) {
            return bump(super.computeIfPresent(key, remappingFunction));
        }

        @Override
        public synchronized Object merge(Object key, Object value, java.util.function.BiFunction<? super Object, ? super Object, ?> remappingFunction) {
            return bump(super.merge(key, value, remappingFunction));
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
            Properties properties = new VersionedProperties();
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
