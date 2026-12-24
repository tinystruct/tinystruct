package org.tinystruct.system;

import org.tinystruct.Application;
import org.tinystruct.ApplicationException;
import org.tinystruct.ApplicationRuntimeException;
import org.tinystruct.system.annotation.Action.Mode;
import org.tinystruct.application.Action;
import org.tinystruct.application.ActionRegistry;
import org.tinystruct.application.Context;
import org.tinystruct.system.cli.CommandLine;
import org.tinystruct.system.logging.LoggerConfigurer;
import org.tinystruct.system.util.TextFileLoader;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Collection;
import java.util.StringTokenizer;
import java.util.concurrent.ConcurrentHashMap;

public final class ApplicationManager {
    public static final String VERSION = "1.8.5";
    private static final ConcurrentHashMap<String, Application> applications = new ConcurrentHashMap<>();
    private static final ActionRegistry ROUTE_REGISTRY_INSTANCE = ActionRegistry.getInstance();
    private static Configuration<String> settings;
    private static volatile boolean initialized = false;

    private ApplicationManager() {
    }

    /**
     * Initialize the ApplicationManager with a configuration.
     *
     * @param config Configuration for the ApplicationManager.
     * @throws ApplicationException If an error occurs during initialization.
     */
    public static void init(final Configuration<String> config) throws ApplicationException {
        settings = config;
        init();
    }

    /**
     * Initialize the ApplicationManager using default configuration.
     *
     * @throws ApplicationException If an error occurs during initialization.
     */
    public static void init() throws ApplicationException {
        if (initialized) return;

        synchronized (ApplicationManager.class) {
            if (initialized) return;

            settings = (settings == null) ? new Settings("application.properties") : settings;
            // Setup logging configuration
            LoggerConfigurer.setup(settings);

            // Generate Command Script
            generateDispatcherCommand(VERSION, false);

            if (!settings.get("default.import.applications").trim().isEmpty()) {
                StringTokenizer tokenizer = new StringTokenizer(settings.get("default.import.applications"), ";");
                while (tokenizer.hasMoreTokens()) {
                    String appClassName = tokenizer.nextToken().trim();
                    if (!appClassName.isEmpty()) {
                        try {
                            Application app = (Application) Class.forName(appClassName).getDeclaredConstructor().newInstance();
                            ApplicationManager.install(app);
                        } catch (InstantiationException | IllegalAccessException | ClassNotFoundException |
                                 InvocationTargetException | NoSuchMethodException e) {
                            throw new ApplicationException(e.toString(), e);
                        }
                    }
                }
            }

            initialized = true;
        }
    }

    /**
     * Generate the dispatcher command script.
     *
     * @param version Version of the dispatcher script.
     * @param force   Force generation of the script even if it exists.
     * @throws ApplicationException If an error occurs during script generation.
     */
    public static void generateDispatcherCommand(String version, boolean force) throws ApplicationException {
        String scriptName = Platform.isWindows() ? "dispatcher.cmd" : "dispatcher";
        String userDir = System.getProperty("user.dir");
        if (userDir.endsWith(File.separator + "bin"))
            userDir = userDir.substring(0, userDir.length() - 4);

        String paths = userDir + File.separator + "bin" + File.separator + scriptName;
        String origin = paths;
        Path path = Paths.get(paths);
        if (force || (!Files.exists(Paths.get(scriptName)) && !Files.exists(path))) {
            try {
                while (!Files.exists(path)) {
                    paths = paths.substring(0, paths.lastIndexOf(File.separator));
                    path = Paths.get(paths);
                    Files.createDirectories(path);
                }

                path = Paths.get(origin);
                if (!Files.exists(path)) {
                    Files.createFile(path);
                    if (!Platform.isWindows())
                        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"));
                }

                String cmd = null;
                try (InputStream in = ApplicationManager.class.getResourceAsStream("/" + scriptName)) {
                    if (null != in) {
                        TextFileLoader loader = new TextFileLoader(in);
                        cmd = loader.getContent().toString();
                        cmd = cmd.replaceAll("\\{%VERSION%}", version);
                    }
                } catch (IOException e) {
                    throw new ApplicationRuntimeException(e.getMessage(), e);
                }

                if (cmd != null) {
                    try (BufferedWriter writer = Files.newBufferedWriter(path)) {
                        writer.write(cmd);
                    }
                }
            } catch (IOException e) {
                throw new ApplicationException(e.getMessage(), e);
            }
        }
    }

    /**
     * Install an application.
     *
     * @param app Application to be installed.
     */
    public static void install(Application app) {
        if (settings == null)
            throw new ApplicationRuntimeException("Application configuration has not been initialized or specified.");
        if (!applications.containsKey(app.getName())) {
            app.setConfiguration(settings);
            applications.putIfAbsent(app.getName(), app);
        }
    }

    /**
     * Install an application with a specific configuration.
     *
     * @param app    Application to be installed.
     * @param config Configuration for the installed application.
     */
    public static void install(Application app, Configuration<String> config) {
        settings = config;
        try {
            init();
        } catch (ApplicationException e) {
            throw new ApplicationRuntimeException(e.getMessage(), e.getRootCause());
        }

        install(app);
    }

    /**
     * Uninstall an application.
     *
     * @param application Application to be uninstalled.
     * @return True if the application was uninstalled successfully, false otherwise.
     */
    public static boolean uninstall(Application application) {
        applications.remove(application.getName());

        ActionRegistry actionRegistry = ROUTE_REGISTRY_INSTANCE;
        Object[] list = actionRegistry.list().toArray();

        Action action;
        boolean removed = false;
        for (Object item : list) {
            action = (Action) item;

            if (action.getApplicationName().equalsIgnoreCase(application.getName())) {
                removed = actionRegistry.remove(action) || removed;
            }
        }

        return removed;
    }

    /**
     * Get an application by its class ID.
     *
     * @param clsid Class ID of the application.
     * @return The application with the specified class ID.
     */
    public static Application get(String clsid) {
        return applications.get(clsid);
    }

    /**
     * Get a collection of all installed applications.
     *
     * @return Collection of installed applications.
     */
    public static Collection<Application> list() {
        return applications.values();
    }

    /**
     * Call an action with a specific context.
     *
     * @param path    Path of the action.
     * @param context Context for the action.
     * @return The result of the action execution.
     * @throws ApplicationException If an error occurs during action execution.
     */
    public static Object call(final String path, final Context context) throws ApplicationException {
        return call(path, context, Mode.DEFAULT);
    }

    /**
     * Return whether the action matched for {@code path} and {@code mode} is marked asynchronous.
     *
     * @param path Path of the action.
     * @param mode Mode of the execution.
     * @return {@code true} if a matching action exists with {@code isAsync = true}.
     */
    public static boolean isAsync(final String path, final Mode mode) {
        if (path == null || path.trim().isEmpty()) {
            return false;
        }
        Action action = ROUTE_REGISTRY_INSTANCE.getAction(path, mode);
        return action != null && action.isAsync();
    }

    /**
     * Call an action with a specific context.
     *
     * @param path    Path of the action.
     * @param context Context for the action.
     * @param mode    Mode of the execution.
     * @return The result of the action execution.
     * @throws ApplicationException If an error occurs during action execution.
     */
    public static Object call(final String path, final Context context, final Mode mode) throws ApplicationException {
        if (path == null || path.trim().isEmpty()) {
            throw new ApplicationException(
                    "Invalid: empty path", 400);
        }

        if (context != null && context.getAttribute("--help") != null) {
            CommandLine command;
            if ((command = ROUTE_REGISTRY_INSTANCE.getCommand(path, mode)) != null)
                return command;
        }

        Action action = ROUTE_REGISTRY_INSTANCE.getAction(path, mode);
        return execute(action, path, context, mode);
    }

    /**
     * Execute a pre-resolved {@link Action} with the given context and mode.
     *
     * @param action  Resolved action (may be {@code null}, in which case a 404 is thrown).
     * @param path    Path of the action.
     * @param context Context for the action.
     * @param mode    Mode of the execution.
     * @return The result of the action execution.
     * @throws ApplicationException If an error occurs during action execution.
     */
    public static Object execute(final Action action, final String path, final Context context, final Mode mode) throws ApplicationException {
        if (action == null) {
            throw new ApplicationException(
                    "No matching function found for path [" + path + "]. Ensure the path is correct and the function is public.", 404);
        }

        if (action.getMode() != Mode.DEFAULT && action.getMode() != mode) {
            throw new ApplicationException("The action is not allowed to be executed.", 400);
        }

        Context previous = action.getContext();
        if (context != null) {
            context.setAttribute("REQUEST_PATH", path);
            action.setContext(context);
        }

        try {
            return action.execute();
        } finally {
            if (context != null) {
                action.restoreContext(previous);
            }
        }
    }

    /**
     * Get the configuration of the ApplicationManager.
     *
     * @return Configuration of the ApplicationManager.
     */
    public static Configuration<String> getConfiguration() {
        return settings;
    }
}
