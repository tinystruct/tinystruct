/*******************************************************************************
 * Copyright  (c) 2023 James Mover Zhou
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
package org.tinystruct.data;

import org.tinystruct.ApplicationException;
import org.tinystruct.ApplicationRuntimeException;
import org.tinystruct.data.repository.Type;
import org.tinystruct.system.Configuration;
import org.tinystruct.system.Settings;

import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Manages database connections and provides thread-safe access to them.
 */
public final class ConnectionManager implements Runnable {

    private final static Logger logger = Logger.getLogger(ConnectionManager.class.getName());

    /**
     * JDBC connection-string parameters whose value is a filesystem path to a certificate or key
     * file. JDBC drivers open these with {@code new FileInputStream(path)} and never look at the
     * classpath, so when the configured value is a bare or relative name that is not found relative
     * to the working directory but <em>is</em> present on the classpath (typically bundled under
     * {@code src/main/resources}), it is rewritten to an absolute filesystem path. Resources packed
     * inside a jar are extracted to a temporary file that is deleted on JVM exit.
     */
    private static final Set<String> CLASSPATH_RESOLVABLE_FILE_PARAMS =
            new HashSet<>(Arrays.asList("sslrootcert", "sslcert"));

    private static final int DEFAULT_MAX_IDLE_CONNECTIONS = 10;

    private final ConcurrentLinkedQueue<Connection> connections;
    private final String driverName;
    private String url;
    private String user;
    private String password;
    private final int maxConnections;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Lock lock = new ReentrantLock();

    private String database;
    private volatile boolean pending;

    // Private constructor to ensure singleton pattern
    private ConnectionManager() {
        this.connections = new ConcurrentLinkedQueue<>();
        Configuration<String> config = new Settings();
        this.driverName = config.get("driver");
        loadDatabaseDriver();
        loadDatabaseConfig(config);
        // Maximum number of idle connections kept for reuse. Unset used to mean 0.
        String max = config.get("database.connections.max").trim();
        this.maxConnections = max.isEmpty() ? DEFAULT_MAX_IDLE_CONNECTIONS : Integer.parseInt(max);
        this.pending = false;
    }

    /**
     * Get the singleton instance of ConnectionManager.
     *
     * @return The ConnectionManager instance.
     */
    public static ConnectionManager getInstance() {
        return SingletonHolder.manager;
    }

    private void loadDatabaseDriver() {
        try {
            assert driverName != null && !driverName.isEmpty();
            Class.forName(driverName).getDeclaredConstructor().newInstance();
        } catch (Exception e) {
            throw new ApplicationRuntimeException(e.getMessage(), e);
        }
    }

    private void loadDatabaseConfig(Configuration<String> config) {
        // Load and process database configuration here
        this.database = config.get("database").trim();
        String dbUrl = config.get("database.url");
        String dbUser = config.get("database.user");
        String dbPassword = config.get("database.password").trim();

        String dbType = getConfiguredType().name().toLowerCase();
        if (null != dbUrl && !"h2".equalsIgnoreCase(dbType) && !"sqlite".equalsIgnoreCase(dbType)) {
            try {
                URI dbUri;
                if (dbUrl.startsWith("jdbc:" + dbType + "://")) {
                    dbUri = new URI(dbUrl.substring("jdbc:".length()));
                } else {
                    if (!dbUrl.startsWith(dbType + "://")) {
                        dbUri = new URI(dbType + "://" + dbUrl);
                    } else {
                        dbUri = new URI(dbUrl);
                    }
                }
                if (dbUri.getUserInfo() != null) {
                    String[] userInfoParts = dbUri.getUserInfo().split(":", 2);
                    dbUser = userInfoParts[0];
                    if (userInfoParts.length > 1) {
                        dbPassword = userInfoParts[1];
                    }
                }
                StringBuilder builder = new StringBuilder();
                builder.append("jdbc:").append(dbType).append("://");
                builder.append(dbUri.getHost());
                builder.append(":");

                if (dbUri.getPort() != -1) {
                    builder.append(dbUri.getPort());
                } else {
                    if ("postgresql".equalsIgnoreCase(dbType)) {
                        builder.append(5432);
                    } else if ("sqlserver".equalsIgnoreCase(dbType)) {
                        builder.append(1433);
                    } else {
                        builder.append(3306);
                    }
                }

                if (dbUri.getPath() != null) {
                    builder.append(dbUri.getPath().replaceAll("//", "/"));
                }

                if (dbUri.getQuery() != null) {
                    builder.append("?");
                    builder.append(resolveClasspathFileParams(dbUri.getQuery()));
                }

                dbUrl = builder.toString();
            } catch (URISyntaxException e) {
                logger.severe(e.getMessage());
            }
        }

        this.url = dbUrl;
        this.user = dbUser;
        this.password = dbPassword;
    }

    /**
     * Rewrites certificate/key parameters in a JDBC query string so their values point at an
     * absolute filesystem path. Values that are already an absolute readable file are left as-is;
     * values that resolve relative to the working directory are made absolute; values that are not
     * on the filesystem at all but are found on the classpath (e.g. under {@code src/main/resources})
     * are resolved to their real location, extracting to a temporary file when packaged inside a jar.
     * Unknown values are returned untouched so the driver can surface its own error.
     *
     * @param query the raw query component of the JDBC URL (may be {@code null})
     * @return the query with resolvable file parameters rewritten, or the original value unchanged
     */
    static String resolveClasspathFileParams(String query) {
        if (query == null || query.isEmpty() || query.indexOf('=') < 0) {
            return query;
        }

        String[] pairs = query.split("&");
        StringBuilder rebuilt = new StringBuilder(query.length() + 64);
        boolean changed = false;
        for (int i = 0; i < pairs.length; i++) {
            if (i > 0) {
                rebuilt.append('&');
            }
            String pair = pairs[i];
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                rebuilt.append(pair);
                continue;
            }
            String key = pair.substring(0, eq);
            String value = pair.substring(eq + 1);
            if (!value.isEmpty() && CLASSPATH_RESOLVABLE_FILE_PARAMS.contains(key.toLowerCase())) {
                String resolved = resolveFilePath(value);
                if (!resolved.equals(value)) {
                    value = resolved;
                    changed = true;
                }
            }
            rebuilt.append(key).append('=').append(value);
        }

        return changed ? rebuilt.toString() : query;
    }

    /**
     * Resolves a single certificate/key parameter value to an absolute filesystem path. See
     * {@link #resolveClasspathFileParams(String)} for the resolution order. Any failure is logged
     * and the original value is returned unchanged.
     *
     * @param value the configured parameter value
     * @return an absolute path (forward-slash separated) when it could be resolved, otherwise {@code value}
     */
    private static String resolveFilePath(String value) {
        try {
            Path direct = Paths.get(value);
            if (Files.isReadable(direct)) {
                // Present on the filesystem (absolute, or relative to the working directory):
                // hand the driver an absolute path so it no longer depends on the launch directory.
                return direct.toAbsolutePath().normalize().toString().replace('\\', '/');
            }

            String resource = value.replace('\\', '/');
            while (resource.startsWith("./")) {
                resource = resource.substring(2);
            }
            while (resource.startsWith("/")) {
                resource = resource.substring(1);
            }
            if (resource.isEmpty()) {
                return value;
            }

            ClassLoader loader = Thread.currentThread().getContextClassLoader();
            if (loader == null) {
                loader = ConnectionManager.class.getClassLoader();
            }

            URL located = loader.getResource(resource);
            if (located == null) {
                return value;
            }

            if ("file".equalsIgnoreCase(located.getProtocol())) {
                return Paths.get(located.toURI()).toAbsolutePath().normalize().toString().replace('\\', '/');
            }

            // Packaged inside a jar (or served from another non-file source): extract a copy so the
            // driver has a real file to open.
            String fileName = resource.substring(resource.lastIndexOf('/') + 1);
            int dot = fileName.lastIndexOf('.');
            String prefix = (dot > 0 ? fileName.substring(0, dot) : fileName) + "-";
            String suffix = dot > 0 ? fileName.substring(dot) : "";
            if (prefix.length() < 3) {
                prefix = "tinystruct-" + prefix;
            }
            Path temp = Files.createTempFile(prefix, suffix);
            temp.toFile().deleteOnExit();
            try (InputStream in = loader.getResourceAsStream(resource)) {
                if (in == null) {
                    return value;
                }
                Files.copy(in, temp, StandardCopyOption.REPLACE_EXISTING);
            }
            return temp.toAbsolutePath().normalize().toString().replace('\\', '/');
        } catch (Exception e) {
            logger.log(Level.WARNING, "Could not resolve database certificate path '" + value
                    + "' from the classpath; leaving it unchanged.", e);
            return value;
        }
    }

    private Type getConfiguredType() {
        int index = -1, length = Type.values().length;
        for (int i = 0; i < length; i++) {
            if (this.driverName.contains(Type.values()[i].name().toLowerCase())) {
                index = i;
                break;
            }
        }

        switch (index) {
            case 0:
                return Type.MySQL;
            case 1:
                return Type.SQLServer;
            case 2:
                return Type.SQLite;
            case 3:
                return Type.H2;
            case 5:
                return Type.PostgreSQL;
            default:
                break;
        }
        return Type.MySQL;
    }

    /**
     * Get the current database name.
     *
     * @return The database name.
     */
    public String getDatabase() {
        return database;
    }

    /**
     * Set the database name.
     *
     * @param database The new database name.
     */
    public void setDatabase(String database) {
        this.database = database;
    }

    /**
     * Adds a connection to the queue for reuse.
     *
     * @param connection The connection to be added.
     */
    public void flush(Connection connection) {
        lock.lock();
        try {
            connections.add(connection);
            if (connections.size() == 1) return;

            if (connections.size() > maxConnections && !pending) {
                pending = true;
                logger.severe("The connection pool size (" + connections.size() + ") is out of the max number.");
                executor.submit(this);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Gets a connection from the queue if available, or creates a new one.
     *
     * @return A connection object.
     * @throws ApplicationException If there is an error creating a new connection.
     */
    public Connection getConnection() throws ApplicationException {
        lock.lock();
        try {
            // Skip stale pooled connections in a loop; the old recursion went one stack frame
            // deeper for every closed connection in the queue.
            Connection connection;
            while ((connection = connections.poll()) != null) {
                try {
                    if (!connection.isClosed()) {
                        return connection;
                    }
                    logger.severe("Found an invalid connection, removing it.");
                } catch (SQLException ex) {
                    handleSQLException("Error while checking connection status.", ex);
                }
            }
            return createNewConnection();
        } finally {
            lock.unlock();
        }
    }

    private Connection createNewConnection() throws ApplicationException {
        try {
            Connection connection = user == null || user.trim().isEmpty() ?
                    DriverManager.getConnection(url) :
                    DriverManager.getConnection(url, user, password);
            logger.log(Level.INFO, "System default database: " + connection.getCatalog());

            if (!this.database.isEmpty() && !connection.getCatalog().equalsIgnoreCase(this.database))
                connection.setCatalog(this.database);

            return connection;
        } catch (SQLException ex) {
            throw new ApplicationException(ex.getMessage(), ex);
        }
    }

    /**
     * Get the size of the connection queue.
     *
     * @return The size of the connection queue.
     */
    public int size() {
        return connections.size();
    }

    @Override
    public void run() {
        clear();
    }

    /**
     * Clears excess connections from the queue, maintaining the maximum allowed connections.
     */
    public void clear() {
        lock.lock();

        try {
            if (pending) {
                while (connections.size() > maxConnections) {
                    try (Connection current = connections.poll()) {
                        assert current != null;
                        logger.info("Released 1 connection.");
                    } catch (SQLException ex) {
                        handleSQLException("Error while closing connection.", ex);
                    }
                }
                pending = false;
            }
        } finally {
            lock.unlock();
        }
    }

    public void shutdownExecutor() throws InterruptedException {
        logger.info("Shutting down executor...");
        executor.shutdown(); // Stop accepting new tasks
        if (!executor.awaitTermination(10, TimeUnit.SECONDS)) { // Wait for tasks to complete
            logger.warning("Executor did not terminate in the specified time. Forcing shutdown...");
            executor.shutdownNow(); // Force shutdown
        }
        logger.info("Executor shut down successfully.");
    }

    private void handleSQLException(String message, SQLException ex) {
        logger.log(Level.WARNING, message + " Message: " + ex.getMessage(), ex);
    }

    private enum DatabaseType {
        MYSQL, SQLSERVER, SQLITE, H2, POSTGRESQL
    }

    private static final class SingletonHolder {
        static final ConnectionManager manager = new ConnectionManager();
    }
}
