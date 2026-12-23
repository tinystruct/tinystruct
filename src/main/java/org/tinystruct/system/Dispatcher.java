/*******************************************************************************
 * Copyright  (c) 2013, 2026 James M. ZHOU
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

import org.tinystruct.*;
import org.tinystruct.application.Context;
import org.tinystruct.data.DatabaseOperator;
import org.tinystruct.data.repository.Type;
import org.tinystruct.data.tools.*;
import org.tinystruct.system.annotation.Action;
import org.tinystruct.system.annotation.Argument;
import org.tinystruct.system.cli.CommandLine;
import org.tinystruct.system.cli.Kernel32;
import org.tinystruct.system.event.UpgradeEvent;
import org.tinystruct.system.util.StringUtilities;
import org.tinystruct.system.util.URLResourceLoader;
import org.tinystruct.transfer.http.ReadableByteChannelWrapper;

import java.awt.*;
import java.io.*;
import java.lang.reflect.InvocationTargetException;
import java.net.InetAddress;
import java.net.MalformedURLException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.rmi.NotBoundException;
import java.rmi.RemoteException;
import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;
import java.rmi.server.RMIServerSocketFactory;
import java.rmi.server.UnicastRemoteObject;
import java.security.MessageDigest;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.*;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@Action(value = "", description = "A command line tool for tinystruct framework",
        options = {
                @Argument(key = "import", description = "Import application"),
                @Argument(key = "allow-remote-access", description = "Allow to be accessed remotely"),
                @Argument(key = "remote-token", description = "Shared authentication token for remote access"),
                @Argument(key = "remote-bind", description = "Bind address for remote access (default: 127.0.0.1)"),
                @Argument(key = "host", description = "Host name / IP"),
                @Argument(key = "logo", description = "Print logo"),
                @Argument(key = "mode", description = "Specify the mode of execution such as CLI, GET, POST, PUT, etc."),
                @Argument(key = "settings", description = "Print settings"),
                @Argument(key = "version", description = "Print version"),
                @Argument(key = "help", description = "Print help information")
        }, mode = Action.Mode.CLI)
@SuppressWarnings("deprecation")
public class Dispatcher extends AbstractApplication implements RemoteDispatcher {
    public static final String OK = "OK!";
    private static final Logger logger = Logger.getLogger(Dispatcher.class.getName());
    private boolean virtualTerminal;
    /** Set when a local command fails, so the launcher can exit with a non-zero status. */
    private volatile boolean failed;
    private final EventDispatcher eventDispatcher = EventDispatcher.getInstance();

    /**
     * Main functionality.
     *
     * @param args arguments
     */
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws RemoteException {
        try {
            DispatcherRunner runner = new DispatcherRunner();
            int status = runner.run(args);
            if (status != 0) {
                System.exit(status);
            }
        } catch (Exception e) {
            logger.log(Level.SEVERE, "Fatal error in dispatcher: " + e.getMessage(), e);
            System.exit(1);
        }
    }

    /**
     * Internal runner class to encapsulate the main method logic.
     */
    private static class DispatcherRunner {
        private final Settings config;
        private final Context context;
        private final Dispatcher dispatcher;
        private final List<String> commands = new ArrayList<>();
        private boolean remote = false;
        private RemoteDispatcher remoteDispatcher = null;
        private boolean disableHelper = false;

        public DispatcherRunner() {
            this.config = initializeConfiguration();
            this.context = new ApplicationContext();
            this.dispatcher = new Dispatcher();
            ApplicationManager.install(dispatcher, config);
        }

        /**
         * Runs the dispatcher.
         *
         * @return 0 on success, 1 when a local command failed
         */
        public int run(String[] args) throws RemoteException {
            if (args.length == 0) {
                System.out.println(dispatcher.help());
                return 0;
            }

            parseArguments(args);
            // Give AI coding agents the tinystruct instructions; the explicit "agents" command reports for itself
            if (!commands.contains("agents"))
                dispatcher.generateAgentFilesIfMissing();
            handleRemoteAccess();
            handleRemoteConnection();
            installApplications();
            executeCommands();
            return dispatcher.failed ? 1 : 0;
        }

        private Settings initializeConfiguration() {
            Settings config = new Settings();
            if (config.get("system.directory") == null || "".equals(config.get("system.directory"))) {
                config.set("system.directory", System.getProperty("user.dir"));
            }
            return config;
        }

        private void parseArguments(String[] args) {
            int start = extractCommands(args);
            parseOptions(args, start);
        }

        private int extractCommands(String[] args) {
            int start = 0;
            if (!args[0].startsWith("--") && !args[0].startsWith("-")) {
                commands.add(args[0]);
                start = 1;
            }
            return start;
        }

        private void parseOptions(String[] args, int start) {
            for (int i = start; i < args.length; i++) {
                String arg = args[i];
                if (arg.startsWith("--")) {
                    boolean consumedNext = parseLongOption(args, i);
                    if (consumedNext) {
                        i++; // Skip the value in next iteration only when it was consumed
                    }
                } else if (arg.startsWith("-D")) {
                    parseSystemProperty(arg);
                } else {
                    commands.add(arg);
                }
            }
        }

        /**
         * Parse a long option starting at args[index].
         * Returns true if the next token in args[] was consumed as the value.
         */
        private boolean parseLongOption(String[] args, int index) {
            String arg = args[index];
            String value = null;
            boolean consumedNext = false;

            // Support --key=value form
            if (arg.contains("=")) {
                String[] parts = arg.split("=", 2);
                arg = parts[0];
                value = parts.length > 1 ? parts[1].trim() : null;
            }

            // If not in --key=value form, try to take the next token as value when it's not another option
            if (value == null && index + 1 < args.length && !args[index + 1].startsWith("--")) {
                value = args[index + 1].trim();
                consumedNext = true;
            }

            if (value != null && !value.isEmpty()) {
                setContextAttribute(arg, value);
            } else {
                // keep the previous behavior of setting a flag when no value was supplied
                context.setAttribute(arg, true);
            }

            return consumedNext;
        }

        @SuppressWarnings("unchecked")
        private void setContextAttribute(String key, String value) {
            Object existing = context.getAttribute(key);
            if (existing != null) {
                List<String> list;
                if (existing instanceof List) {
                    list = (List<String>) existing;
                } else {
                    list = new ArrayList<>();
                    list.add(existing.toString());
                }
                list.add(value);
                context.setAttribute(key, list);
            } else {
                context.setAttribute(key, value);
            }
        }

        private void parseSystemProperty(String arg) {
            try {
                String[] parts = arg.substring(2).split("=", 2);
                if (parts.length == 2) {
                    System.setProperty(parts[0], parts[1]);
                } else {
                    logger.warning("Invalid system property format: " + arg);
                }
            } catch (Exception e) {
                logger.warning("Failed to set system property: " + arg + " - " + e.getMessage());
            }
        }

        private void handleRemoteAccess() {
            if (context.getAttribute("--allow-remote-access") != null) {
                startRemoteAccessThread();
                disableHelper = true;
            }
        }

        private void startRemoteAccessThread() {
            final Context startupContext = this.context;
            Thread remoteThread = new Thread(() -> {
                try {
                    dispatcher.bind(dispatcher, startupContext);
                } catch (Exception e) {
                    logger.log(Level.SEVERE, "Failed to start remote access: " + e.getMessage(), e);
                }
            });
            remoteThread.setDaemon(true);
            remoteThread.start();
        }

        private void handleRemoteConnection() {
            String host = (String) context.getAttribute("--host");
            if (host != null) {
                try {
                    Registry registry = LocateRegistry.getRegistry(host);
                    remoteDispatcher = (RemoteDispatcher) registry.lookup("Dispatcher");
                    remote = true;
                } catch (RemoteException e) {
                    logger.severe("Remote connection failed: " + e.getMessage());
                    System.exit(1);
                } catch (NotBoundException e) {
                    logger.severe("Remote dispatcher not found: " + e.getMessage());
                    System.exit(1);
                }
            }
        }

        private void installApplications() throws RemoteException {
            Object importValue = context.getAttribute("--import");
            if (importValue != null && !Boolean.parseBoolean(importValue.toString())) {
                List<String> applications = getApplicationList(importValue);
                if (remote) {
                    remoteDispatcher.install(buildRemoteInstallConfig(), applications);
                } else {
                    dispatcher.install(config, applications);
                }
            } else {
                dispatcher.install(config, null);
            }
        }

        private Configuration<String> buildRemoteInstallConfig() {
            String token = null;
            Object cliToken = context.getAttribute("--remote-token");
            if (cliToken != null && !"true".equalsIgnoreCase(cliToken.toString().trim())) {
                token = cliToken.toString().trim();
            }
            if (token == null || token.isEmpty()) {
                token = config.get("dispatcher.remote.token");
            }
            if (token == null || token.isEmpty()) {
                String envToken = System.getenv("TINYSTRUCT_REMOTE_TOKEN");
                token = envToken != null ? envToken.trim() : "";
            }
            return new RemoteInstallCredentials(token);
        }

        @SuppressWarnings("unchecked")
        private List<String> getApplicationList(Object importValue) {
            if (importValue instanceof List) {
                return (List<String>) importValue;
            } else {
                return List.of(importValue.toString());
            }
        }

        private void executeCommands() throws RemoteException {
            if (remote) {
                executeRemoteCommands();
                System.exit(0);
            } else {
                executeLocalCommands();
            }
        }

        private void executeRemoteCommands() throws RemoteException {
            if (!commands.isEmpty()) {
                Object lastOutput = null;
                boolean isPiped = false;
                try {
                    if (System.in.available() > 0) {
                        byte[] bytes = System.in.readAllBytes();
                        if (bytes.length > 0) {
                            lastOutput = new String(bytes).trim();
                            isPiped = true;
                        }
                    }
                } catch (IOException e) {
                    // ignore
                }

                if (isPiped) {
                    Map<String, String> placeholders = new HashMap<>();
                    for (String key : context.getAttributeNames()) {
                        Object value = context.getAttribute(key);
                        if (value instanceof String && ((String) value).contains("{}")) {
                            placeholders.put(key, (String) value);
                        }
                    }

                    for (String command : commands) {
                        String currentCommand = command;
                        if (lastOutput != null && !lastOutput.toString().equals(OK) && !lastOutput.toString().isEmpty()) {
                            String outputStr = lastOutput.toString();
                            boolean consumed = false;

                            if (currentCommand != null && currentCommand.contains("{}")) {
                                currentCommand = currentCommand.replace("{}", outputStr);
                                consumed = true;
                            }

                            for (Map.Entry<String, String> entry : placeholders.entrySet()) {
                                context.setAttribute(entry.getKey(), entry.getValue().replace("{}", outputStr));
                                consumed = true;
                            }

                            if (!consumed && currentCommand != null) {
                                currentCommand += "/" + outputStr;
                            }
                        } else {
                            for (Map.Entry<String, String> entry : placeholders.entrySet()) {
                                context.setAttribute(entry.getKey(), entry.getValue());
                            }
                        }
                        lastOutput = remoteDispatcher.execute(currentCommand, context);
                        System.out.print(lastOutput);
                    }
                } else {
                    for (String command : commands) {
                        System.out.print(remoteDispatcher.execute(command, context));
                    }
                }
            } else {
                System.out.print(remoteDispatcher.execute(null, context));
            }
        }

        private void executeLocalCommands() throws RemoteException {
            if (!commands.isEmpty()) {
                Object lastOutput = null;
                boolean isPiped = false;
                try {
                    if (System.in.available() > 0) {
                        byte[] bytes = System.in.readAllBytes();
                        if (bytes.length > 0) {
                            lastOutput = new String(bytes).trim();
                            isPiped = true;
                        }
                    }
                } catch (IOException e) {
                    // ignore
                }

                if (isPiped) {
                    Map<String, String> placeholders = new HashMap<>();
                    for (String key : context.getAttributeNames()) {
                        Object value = context.getAttribute(key);
                        if (value instanceof String && ((String) value).contains("{}")) {
                            placeholders.put(key, (String) value);
                        }
                    }

                    for (String command : commands) {
                        if (!disableHelper || command != null) {
                            String currentCommand = command;
                            if (lastOutput != null && !lastOutput.toString().equals(OK) && !lastOutput.toString().isEmpty()) {
                                String outputStr = lastOutput.toString();
                                boolean consumed = false;

                                if (currentCommand != null && currentCommand.contains("{}")) {
                                    currentCommand = currentCommand.replace("{}", outputStr);
                                    consumed = true;
                                }

                                for (Map.Entry<String, String> entry : placeholders.entrySet()) {
                                    context.setAttribute(entry.getKey(), entry.getValue().replace("{}", outputStr));
                                    consumed = true;
                                }

                                if (!consumed && currentCommand != null) {
                                    currentCommand += "/" + outputStr;
                                }
                            } else {
                                for (Map.Entry<String, String> entry : placeholders.entrySet()) {
                                    context.setAttribute(entry.getKey(), entry.getValue());
                                }
                            }
                            lastOutput = dispatcher.execute(currentCommand, context);
                        }
                    }
                } else {
                    for (String command : commands) {
                        if (!disableHelper || command != null) {
                            dispatcher.execute(command, context);
                        }
                    }
                }
            } else if (!disableHelper) {
                dispatcher.execute(null, context);
            }
        }
    }

    @Override
    public Object execute(String command, Context context) throws RemoteException {
        Object output = OK;
        try {
            // Execute the command with the context.
            if (command != null) {
                Action.Mode defaultMode = Action.Mode.CLI;
                Object modeAttribute = context.getAttribute("--mode");
                if (modeAttribute != null) {
                    if (modeAttribute instanceof String) {
                        String mode = ((String) modeAttribute).trim();
                        if (!mode.isEmpty()) {
                            try {
                                // Try to map the provided name to an Action.Mode; fromName may be case-sensitive
                                Action.Mode resolved = Action.Mode.fromName(mode);
                                if (resolved != null) {
                                    defaultMode = resolved;
                                } else {
                                    // fallback to case-insensitive match
                                    try {
                                        defaultMode = Action.Mode.valueOf(mode.toUpperCase(Locale.ROOT));
                                    } catch (IllegalArgumentException iae) {
                                        logger.warning("Unknown mode '" + mode + "', falling back to CLI");
                                    }
                                }
                            } catch (IllegalArgumentException e) {
                                logger.warning("Invalid mode '" + mode + "' supplied, using CLI mode");
                            }
                        }
                    } else {
                        // If user passed a flag without value (e.g. --mode) parseLongOption sets boolean true
                        logger.warning("--mode requires a value (e.g. --mode CLI). Found: " + modeAttribute.getClass().getSimpleName());
                    }
                }
                Object o = ApplicationManager.call(command, context, defaultMode);
                if (o != null) {
                    System.out.println(o);
                    return o;
                }
            } else {
                Dispatcher dispatcher = (Dispatcher) ApplicationManager.get(Dispatcher.class.getName());

                if (context.getAttribute("--version") != null) {
                    output = dispatcher.version();
                } else if (context.getAttribute("--logo") != null) {
                    output = dispatcher.logo();
                } else if (context.getAttribute("--settings") != null) {
                    output = ApplicationManager.call("--settings", context, Action.Mode.CLI);
                } else {
                    output = dispatcher.help();
                }
                System.out.println(output);
            }
        } catch (ApplicationException e) {
            failed = true;
            logger.log(Level.SEVERE, e.getMessage(), e);
            if(e.getMessage().contains("ClassNotFoundException")) {
                logger.info("""
                        * SOLUTION: if it's caused by a ClassNotFoundException, ensuring that all dependencies are properly downloaded and available in the classpath is crucial. The command uses Maven Wrapper (mvnw) to copy all dependencies to a specified directory (lib) will be helpful to resolve the issue:\s
                        .\\mvnw dependency:copy-dependencies -DoutputDirectory=lib
                        """);
            }
        }

        return output;
    }

    /**
     * Install a package.
     */
    @Action(value = "install", description = "Install a package", options = {
            @Argument(key = "app", description = "Packages to be installed")
    }, mode = Action.Mode.CLI)
    public void install() {
        String appName;
        if ((appName = (String) getContext().getAttribute("--app")) == null)
            throw new ApplicationRuntimeException("The app could not be found in the context.");

        System.out.println("Installing...");

        try {
            this.install(getConfiguration(), List.of(appName));
        } catch (RemoteException e) {
            logger.log(Level.SEVERE, e.getMessage(), e);
        }

        System.out.println("Completed installation for " + appName + "!");
    }

    @Override
    public void install(Configuration<String> config, List<String> list) throws RemoteException {
        if (list != null && !list.isEmpty()) {
            // Initialize the application manager with the configuration.
            list.forEach(appName -> {
                try {
                    Application app = (Application) Class.forName(appName).getDeclaredConstructor().newInstance();
                    ApplicationManager.install(app, config);
                } catch (InstantiationException | IllegalAccessException | InvocationTargetException |
                         NoSuchMethodException e) {
                    logger.log(Level.SEVERE, e.getMessage(), e);
                } catch (ClassNotFoundException e) {
                    logger.log(Level.SEVERE, e.getMessage(), e);
                    logger.info("""
                            * SOLUTION: if it's caused by a ClassNotFoundException, ensuring that all dependencies are properly downloaded and available in the classpath is crucial. The command uses Maven Wrapper (mvnw) to copy all dependencies to a specified directory (lib) will be helpful to resolve the issue:\s
                            .\\mvnw dependency:copy-dependencies -DoutputDirectory=lib
                            """);
                }
            });
        }
    }

    /**
     * Update for latest version.
     */
    @Action(value = "update", options = {@Argument(key = "force", description = "Force to update the framework"),
    }, description = "Update for latest version", mode = Action.Mode.CLI)
    public String update() {
        System.out.print("Checking...");
        System.out.println("\rThe current project is based on tinystruct-" + this.color(ApplicationManager.VERSION, FORE_COLOR.green));
        try {
            URLResourceLoader loader = new URLResourceLoader(URI.create("https://repo1.maven.org/maven2/org/tinystruct/tinystruct/maven-metadata.xml").toURL());
            StringBuilder content = loader.getContent();
            String latestVersion = extractAndValidateVersion(content.toString());

            if (getContext().getAttribute("--force") == null && latestVersion.equalsIgnoreCase(ApplicationManager.VERSION))
                return "\r" + this.color("You are already using the latest available Dispatcher version " + ApplicationManager.VERSION + ".", FORE_COLOR.green);

            eventDispatcher.dispatch(new UpgradeEvent(latestVersion));

            ApplicationManager.generateDispatcherCommand(latestVersion, true);
        } catch (ApplicationException | MalformedURLException | IllegalArgumentException e) {
            return e.getMessage();
        }
        return "\rCompleted! \nRun 'bin/dispatcher --help' for more information.";
    }

    /**
     * Download a resource from other servers.
     */
    @Action(value = "download", description = "Download a resource from other servers", options = {
            @Argument(key = "url", description = "URL resource to be downloaded"),
            @Argument(key = "http.proxyHost", description = "Proxy host for http"),
            @Argument(key = "http.proxyPort", description = "Proxy port for http"),
            @Argument(key = "https.proxyHost", description = "Proxy host for https"),
            @Argument(key = "https.proxyPort", description = "Proxy port for https")
    }, mode = Action.Mode.CLI)
    public void download() throws ApplicationException {
        if (getContext().getAttribute("--url") != null) {
            URL uri;
            try {
                uri = URI.create(getContext().getAttribute("--url").toString()).toURL();
                this.download(uri, uri.getFile());
            } catch (MalformedURLException e) {
                throw new ApplicationException(e.getMessage(), e.getCause());
            }
        }
    }

    public void download(URL uri, String destination) throws ApplicationException {
        try (ReadableByteChannel rbc = new ReadableByteChannelWrapper(uri)) {
            if (destination.trim().length() <= 1) {
                destination = uri.toString().replaceAll("http://|https://|/", "+");
            }

            // Remove the suffix after '?' if contains '?'
            if (destination.contains("?")) {
                destination = destination.substring(0, destination.indexOf("?"));
            }

            Path baseDir = Paths.get(new File("").getAbsolutePath()).normalize().toAbsolutePath();
            Path dest = baseDir.resolve(destination).normalize().toAbsolutePath();
            if (!dest.startsWith(baseDir)) {
                throw new ApplicationException("Invalid path: Path traversal detected.");
            }
            String path = dest.toString();
            try {
                Path parent = dest.getParent();
                if (parent != null)
                    Files.createDirectories(parent);
                if (!Files.exists(dest))
                    Files.createFile(dest);
            } catch (IOException e) {
                throw new ApplicationException(e.getMessage(), e.getCause());
            }

            // Use buffered streaming for efficient file download
            try (InputStream inputStream = Channels.newInputStream(rbc);
                 BufferedInputStream bufferedInputStream = new BufferedInputStream(inputStream);
                 FileOutputStream fos = new FileOutputStream(path);
                 BufferedOutputStream bufferedOutputStream = new BufferedOutputStream(fos)) {

                byte[] buffer = new byte[8192]; // 8KB buffer
                int bytesRead;
                while ((bytesRead = bufferedInputStream.read(buffer)) != -1) {
                    bufferedOutputStream.write(buffer, 0, bytesRead);
                }
                bufferedOutputStream.flush();
            } catch (IOException e) {
                throw new ApplicationException(e.getMessage(), e.getCause());
            }
        } catch (Exception e) {
            throw new ApplicationException("Could not be downloaded:" + e.getMessage(), e.getCause());
        }
    }

    /**
     * Execute native command(s).
     */
    @Action(value = "exec", description = "To execute native command(s)", options = {
            @Argument(key = "shell-command", description = "Commands needs to be executed"),
            @Argument(key = "output", description = "Specify a boolean value to determine output of the command")
    }, mode = Action.Mode.CLI)
    public void exec() throws ApplicationException {
        if (getContext().getAttribute("--shell-command") == null) {
            throw new ApplicationException("Invalid shell command");
        }

        boolean output = true;
        if (getContext().getAttribute("--output") != null) {
            output = Boolean.parseBoolean(getContext().getAttribute("--output").toString());
        }

        String cmd = getContext().getAttribute("--shell-command").toString();
        try {
            ProcessBuilder processBuilder = new ProcessBuilder();
            // Use Platform utility class to determine the shell and command
            if (Platform.isWindows()) {
                processBuilder.command("cmd", "/c", cmd);
            } else {
                processBuilder.command("sh", "-c", cmd);
            }

            // Redirect error stream to standard output
            processBuilder.redirectErrorStream(true);

            Process process = processBuilder.start();

            if (output) {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(process.getInputStream(), Charset.defaultCharset()))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        System.out.println(line);
                    }
                }
            }

            // Wait for the process to complete
            int exitCode = process.waitFor();
            if (exitCode != 0) {
                throw new ApplicationException("Command execution failed with exit code: " + exitCode);
            }

        } catch (IOException e) {
            throw new ApplicationException("Failed to execute command: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApplicationException("Command execution was interrupted", e);
        }
    }

    /**
     * Executes the given SQL statement, which may be an INSERT, UPDATE, DELETE, or DDL statement.
     */
    @Action(value = "sql-execute", description = "Executes the given SQL statement or script; statements that return rows are printed. A script stops at the first failing statement; statements already run stay committed", options = {
            @Argument(key = "sql", description = "an SQL Data Manipulation Language (DML) statement, such as INSERT, UPDATE or DELETE; or an SQL statement that returns nothing, such as a DDL statement."),
            @Argument(key = "sql-file", description = "path to a SQL script file to execute")
    }, mode = Action.Mode.CLI)
    public void executeUpdate() throws ApplicationException {
        String sql = null;
        String filePath = null;

        if (getContext().getAttribute("--sql") != null) {
            sql = getContext().getAttribute("--sql").toString();
        } else if (getContext().getAttribute("--sql-file") != null) {
            filePath = getContext().getAttribute("--sql-file").toString();
        } else {
            throw new ApplicationException("Either --sql or --sql-file parameter must be provided.");
        }

        // Validate and split before connecting, so input errors never need a database.
        List<String> statements = null;
        if (filePath != null) {
            Path scriptPath = Paths.get(filePath);
            if (!Files.exists(scriptPath)) {
                throw new ApplicationException("SQL script file not found: " + filePath);
            }
            String script;
            try {
                script = Files.readString(scriptPath, java.nio.charset.StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new ApplicationException("Error reading SQL script file: " + e.getMessage(), e);
            }
            statements = SQLScriptSplitter.split(script);
        }

        try (DatabaseOperator operator = new DatabaseOperator()) {
            operator.disableSafeCheck();

            if (sql != null) {
                try {
                    PreparedStatement ps = operator.createPreparedStatement(sql, false);
                    if (ps.execute()) {
                        int rows = printResultSet(ps.getResultSet());
                        System.out.println("Done! (" + rows + " row(s) returned)");
                    } else {
                        System.out.println("Done! (" + Math.max(ps.getUpdateCount(), 0) + " row(s) affected)");
                    }
                } catch (SQLException | ApplicationException e) {
                    throw new ApplicationException("SQL statement failed: " + e.getMessage(), e);
                }
                return;
            }

            for (int n = 1; n <= statements.size(); n++) {
                String statement = statements.get(n - 1);
                String preview = preview(statement);
                try {
                    PreparedStatement ps = operator.createPreparedStatement(statement, false);
                    if (ps.execute()) {
                        int rows = printResultSet(ps.getResultSet());
                        System.out.println("Executed (" + rows + " row(s) returned): " + preview);
                    } else {
                        System.out.println("Executed (" + Math.max(ps.getUpdateCount(), 0) + " row(s) affected): " + preview);
                    }
                } catch (SQLException | ApplicationException e) {
                    throw new ApplicationException("Statement " + n + " failed: " + e.getMessage()
                            + System.lineSeparator() + "  " + preview, e);
                }
            }
            System.out.println("Script execution completed!");
        }
    }

    /**
     * Returns the first 100 characters of a statement, followed by {@code ...} when it is longer.
     */
    private static String preview(String statement) {
        return statement.length() > 100 ? statement.substring(0, 100) + "..." : statement;
    }

    /**
     * Prints a result set as a {@code |col|col|} table, the same layout as {@code sql-query}.
     *
     * @return the number of data rows printed
     */
    private static int printResultSet(ResultSet set) throws SQLException {
        if (set == null) return 0;
        try (set) {
            int columnCount = set.getMetaData().getColumnCount();
            String[] columns = new String[columnCount];
            int[] maxItems = new int[columnCount];
            for (int i = 0; i < columnCount; i++) {
                columns[i] = set.getMetaData().getColumnName(i + 1);
                maxItems[i] = columns[i].length();
            }

            List<String[]> list = new ArrayList<>();
            list.add(columns);
            while (set.next()) {
                String[] data = new String[columnCount];
                for (int i = 0; i < columnCount; i++) {
                    Object field = set.getObject(i + 1);
                    String fieldValue = (field == null ? "" : field.toString());
                    data[i] = fieldValue;
                    if (fieldValue.length() > maxItems[i]) maxItems[i] = fieldValue.length();
                }
                list.add(data);
            }

            list.forEach(item -> {
                for (int i = 0; i < columnCount; i++) {
                    System.out.print("|" + StringUtilities.rightPadding(item[i], maxItems[i], ' '));
                }
                System.out.println("|");
            });
            return list.size() - 1;
        }
    }

    /**
     * Executes the given SQL statement, which returns a single ResultSet object.
     */
    @Action(value = "sql-query", description = "Executes the given SQL statement, which returns a single ResultSet object", options = {
            @Argument(key = "sql", description = "an SQL statement to be sent to the database, typically a static SQL SELECT statement")
    }, mode = Action.Mode.CLI)
    public void executeQuery() throws ApplicationException {
        if (getContext().getAttribute("--sql") == null) {
            throw new ApplicationException("SQL Statement is required, you can specify it with --sql \"SELECT * FROM table\".");
        }

        String sql = getContext().getAttribute("--sql").toString();
        try (DatabaseOperator operator = new DatabaseOperator()) {
            operator.disableSafeCheck();

            ResultSet set = operator.query(sql);
            int columnCount = set.getMetaData().getColumnCount();
            String[] columns = new String[columnCount];
            int[] maxItems = new int[columnCount];

            if (columnCount > 0) {
                for (int i = 0; i < columnCount; i++) {
                    columns[i] = set.getMetaData().getColumnName(i + 1);
                    maxItems[i] = columns[i].length();
                }
            }

            List<String[]> list = new ArrayList<>();
            list.add(columns);
            while (set.next()) {
                String[] data = new String[columnCount];
                for (int i = 0; i < columns.length; i++) {
                    Object field = set.getObject(i + 1);
                    String fieldValue = (field == null ? "" : field.toString());
                    data[i] = fieldValue;
                    if (fieldValue.length() > maxItems[i]) maxItems[i] = fieldValue.length();
                }
                list.add(data);
            }

            list.forEach(item -> {
                for (int i = 0; i < columns.length; i++) {
                    System.out.print("|" + StringUtilities.rightPadding(item[i], maxItems[i], ' '));
                }
                System.out.println("|");
            });
        } catch (ApplicationException | SQLException e) {
            logger.log(Level.SEVERE, e.getMessage(), e);
        }
    }

    @Override
    public void init() {
        this.setTemplateRequired(false);

        eventDispatcher.registerHandler(UpgradeEvent.class, evt -> {
            String latestVersion = validateVersionString(evt.getLatestVersion());
            System.out.print("\rGot a new version " + latestVersion + "...");
            System.out.print("\rDownloading...");
            try {
                this.download(URI.create("https://repo1.maven.org/maven2/org/tinystruct/tinystruct/" + latestVersion
                        + "/tinystruct-" + latestVersion + "-jar-with-dependencies.jar").toURL(), "lib/tinystruct-" + latestVersion + "-jar-with-dependencies.jar");

                System.out.println("\nDownloaded (" + this.color(latestVersion, FORE_COLOR.green) + ").");
                System.out.print("\rUpdating..");
                boolean git = new File(".git").exists();
                if (git) {
                    runDirectProcess(List.of("git", "pull"), true);
                    System.out.println("Reminder: DO NOT forget to compile it.");
                } else {
                    boolean pom = new File("pom.xml").exists();
                    String mvnwCmd = Platform.isWindows() ? "mvnw.cmd" : "./mvnw";
                    boolean maven = new File(Platform.isWindows() ? "mvnw.cmd" : "mvnw").exists();
                    if (pom && maven) {
                        runDirectProcess(List.of(
                                mvnwCmd,
                                "versions:use-dep-version",
                                "-Dincludes=org.tinystruct:tinystruct",
                                "-DdepVersion=" + latestVersion,
                                "-DforceVersion=true"
                        ), false);

                        // Auto compile the updated project without shell interpolation
                        runDirectProcess(List.of(mvnwCmd, "compile"), true);
                    }
                }
            } catch (ApplicationException | MalformedURLException e) {
                throw new ApplicationRuntimeException(e.getMessage(), e);
            }
        });
    }

    private static final Pattern SAFE_VERSION_PATTERN =
            Pattern.compile("^[0-9]+(\\.[0-9]+){1,3}(-[0-9A-Za-z.-]+)?$");

    /**
     * Commands a remote caller may run without configuration. Everything else is refused unless
     * listed in {@code dispatcher.remote.allowed.commands}: a denylist cannot keep up with CLI
     * actions such as {@code sql-query}, {@code generate} or those of imported applications.
     */
    private static final Set<String> DEFAULT_ALLOWED_REMOTE_COMMANDS = Set.of("say");

    /**
     * Context attributes a remote call without a command may carry. Dispatcher.execute(null, ...)
     * acts on attributes such as {@code --settings}, which prints the whole configuration.
     */
    private static final Set<String> REMOTE_NO_COMMAND_ATTRIBUTES = Set.of("--version", "--help");

    static final ObjectInputFilter RMI_INPUT_FILTER = ObjectInputFilter.Config.createFilter(
            "maxdepth=16;maxrefs=1000;maxarray=1000;maxbytes=262144;"
                    + "org.tinystruct.ApplicationContext;"
                    + "org.tinystruct.application.Context;"
                    + "org.tinystruct.system.Dispatcher$RemoteInstallCredentials;"
                    + "org.tinystruct.system.Settings;"
                    + "org.tinystruct.system.Settings$VersionedProperties;"
                    + "org.tinystruct.system.Configuration;"
                    + "org.tinystruct.system.annotation.Action$Mode;"
                    + "java.util.*;"
                    + "java.util.concurrent.ConcurrentHashMap;"
                    + "java.util.concurrent.ConcurrentHashMap$Segment;"
                    + "java.util.concurrent.locks.ReentrantLock;"
                    + "java.util.concurrent.locks.ReentrantLock$Sync;"
                    + "java.util.concurrent.locks.ReentrantLock$NonfairSync;"
                    + "java.util.concurrent.locks.ReentrantLock$FairSync;"
                    + "java.util.concurrent.locks.AbstractQueuedSynchronizer;"
                    + "java.util.concurrent.locks.AbstractOwnableSynchronizer;"
                    + "java.lang.*;"
                    + "!*"
    );

    static String extractAndValidateVersion(String metadataXml) {
        if (metadataXml == null) {
            throw new IllegalArgumentException("Empty maven-metadata.xml response");
        }
        int start = metadataXml.indexOf("<latest>");
        int end = metadataXml.indexOf("</latest>");
        if (start < 0 || end <= start + 8) {
            throw new IllegalArgumentException("Missing <latest> tag in maven-metadata.xml");
        }
        return validateVersionString(metadataXml.substring(start + 8, end).trim());
    }

    static String validateVersionString(String version) {
        if (version == null || !SAFE_VERSION_PATTERN.matcher(version).matches() || version.contains("..")) {
            throw new IllegalArgumentException("Refusing invalid version identifier: " + version);
        }
        return version;
    }

    private static void runDirectProcess(List<String> commandArgs, boolean printOutput) throws ApplicationException {
        try {
            ProcessBuilder pb = new ProcessBuilder(commandArgs);
            pb.redirectErrorStream(true);
            Process process = pb.start();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), Charset.defaultCharset()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (printOutput) {
                        System.out.println(line);
                    }
                }
            }
            int exitCode = process.waitFor();
            if (exitCode != 0) {
                throw new ApplicationException("Command execution failed with exit code: " + exitCode);
            }
        } catch (IOException e) {
            throw new ApplicationException("Failed to execute process: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApplicationException("Process execution was interrupted", e);
        }
    }

    private void bind(Dispatcher dispatcher, Context startupContext) {
        try {
            Configuration<String> cfg = getConfiguration() != null ? getConfiguration() : new Settings();
            String remoteToken = resolveRemoteOption(startupContext, "--remote-token", "dispatcher.remote.token", cfg);
            if (remoteToken == null || remoteToken.isEmpty()) {
                String envToken = System.getenv("TINYSTRUCT_REMOTE_TOKEN");
                remoteToken = envToken != null ? envToken.trim() : "";
            }
            if (remoteToken.isEmpty()) {
                logger.severe("Refusing to start RMI remote access without authentication: "
                        + "configure 'dispatcher.remote.token' in application.properties, "
                        + "pass '--remote-token <secret>', or set TINYSTRUCT_REMOTE_TOKEN.");
                return;
            }

            String bindHost = resolveRemoteOption(startupContext, "--remote-bind", "dispatcher.remote.bind", cfg);
            if (bindHost == null || bindHost.isEmpty()) {
                bindHost = "127.0.0.1";
            }
            String allowedSpec = cfg.get("dispatcher.remote.allowed.commands");
            Set<String> allowedCommands = parseAllowedRemoteCommands(allowedSpec);

            InetAddress bindAddress = InetAddress.getByName(bindHost);
            // The stub tells clients where to connect, from java.rmi.server.hostname or else the
            // machine's own address (often a LAN IP). With a loopback-only socket that address has
            // no listener, so lookups work but every call fails; advertise the bound host instead.
            if (!bindAddress.isAnyLocalAddress() && System.getProperty("java.rmi.server.hostname") == null) {
                System.setProperty("java.rmi.server.hostname", bindHost);
            }
            RMIServerSocketFactory serverSocketFactory = new BoundServerSocketFactory(bindAddress);
            GuardedRemoteDispatcher guarded = new GuardedRemoteDispatcher(dispatcher, remoteToken, allowedCommands);

            String name = "Dispatcher";
            RemoteDispatcher stub = (RemoteDispatcher) UnicastRemoteObject.exportObject(
                    guarded, 0, null, serverSocketFactory, RMI_INPUT_FILTER);
            Registry registry = LocateRegistry.createRegistry(1099, null, serverSocketFactory);
            registry.rebind(name, stub);
            logger.warning("Deprecated RMI remote dispatcher bound on " + bindHost
                    + ":1099 (token authentication and ObjectInputFilter enabled).");
        } catch (Exception e) {
            logger.log(Level.SEVERE, "Failed to bind remote dispatcher: " + e.getMessage(), e);
        }
    }

    private String resolveRemoteOption(Context startupContext, String cliKey, String configKey, Configuration<String> cfg) {
        Context effectiveCtx = startupContext != null ? startupContext : getContext();
        if (effectiveCtx != null && effectiveCtx.getAttribute(cliKey) != null) {
            String val = effectiveCtx.getAttribute(cliKey).toString().trim();
            if (!val.isEmpty() && !"true".equalsIgnoreCase(val)) {
                return val;
            }
        }
        String fromCfg = cfg != null ? cfg.get(configKey) : null;
        return fromCfg != null ? fromCfg.trim() : "";
    }

    static Set<String> parseAllowedRemoteCommands(String spec) {
        if (spec == null || spec.trim().isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> set = new HashSet<>();
        for (String part : spec.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                set.add(trimmed);
            }
        }
        return Collections.unmodifiableSet(set);
    }

    static final class BoundServerSocketFactory implements RMIServerSocketFactory {
        private final InetAddress bindAddress;

        BoundServerSocketFactory(InetAddress bindAddress) {
            this.bindAddress = bindAddress;
        }

        @Override
        public ServerSocket createServerSocket(int port) throws IOException {
            return new ServerSocket(port, 50, bindAddress);
        }

        @Override
        public boolean equals(Object o) {
            return (this == o) || (o instanceof BoundServerSocketFactory
                    && Objects.equals(bindAddress, ((BoundServerSocketFactory) o).bindAddress));
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(bindAddress);
        }
    }

    @SuppressWarnings("deprecation")
    static final class GuardedRemoteDispatcher implements RemoteDispatcher {
        private final Dispatcher delegate;
        private final byte[] expectedTokenBytes;
        private final Set<String> explicitlyAllowedCommands;

        GuardedRemoteDispatcher(Dispatcher delegate, String expectedToken, Set<String> explicitlyAllowedCommands) {
            if (expectedToken == null || expectedToken.trim().isEmpty()) {
                throw new IllegalArgumentException("Remote dispatcher token must not be empty");
            }
            this.delegate = Objects.requireNonNull(delegate, "delegate");
            this.expectedTokenBytes = expectedToken.getBytes(StandardCharsets.UTF_8);
            this.explicitlyAllowedCommands = explicitlyAllowedCommands != null
                    ? explicitlyAllowedCommands
                    : Collections.emptySet();
        }

        private void verifyToken(String suppliedToken) throws RemoteException {
            if (suppliedToken == null || !MessageDigest.isEqual(
                    expectedTokenBytes, suppliedToken.getBytes(StandardCharsets.UTF_8))) {
                throw new RemoteException("Unauthorized remote dispatcher invocation");
            }
        }

        static boolean isCommandPermitted(String command, Set<String> explicitlyAllowed) {
            if (command == null || command.trim().isEmpty()) {
                return true; // --version / help check
            }
            String normalized = command.trim();
            while (normalized.startsWith("/")) {
                normalized = normalized.substring(1);
            }
            int slash = normalized.indexOf('/');
            String rootCommand = slash >= 0 ? normalized.substring(0, slash) : normalized;
            if (explicitlyAllowed != null && (explicitlyAllowed.contains(normalized) || explicitlyAllowed.contains(rootCommand))) {
                return true;
            }
            return DEFAULT_ALLOWED_REMOTE_COMMANDS.contains(rootCommand);
        }

        @Override
        public Object execute(String command, Context context) throws RemoteException {
            if (context == null) {
                throw new RemoteException("Missing execution context");
            }
            Object tokenAttr = context.getAttribute("--remote-token");
            verifyToken(tokenAttr != null ? tokenAttr.toString() : null);

            if (!isCommandPermitted(command, explicitlyAllowedCommands)) {
                throw new RemoteException("Command '" + command + "' is blocked for remote execution");
            }

            // Force CLI mode and scrub raw token before delegating
            boolean noCommand = command == null || command.trim().isEmpty();
            ApplicationContext sanitized = new ApplicationContext();
            for (String name : context.getAttributeNames()) {
                if ("--remote-token".equals(name) || "--mode".equals(name)) {
                    continue;
                }
                if (noCommand && !REMOTE_NO_COMMAND_ATTRIBUTES.contains(name)) {
                    continue; // e.g. --settings would print the configuration, secrets included
                }
                sanitized.setAttribute(name, context.getAttribute(name));
            }
            sanitized.setAttribute("--mode", Action.Mode.CLI.name());
            return delegate.execute(command, sanitized);
        }

        @Override
        public void install(Configuration<String> config, List<String> list) throws RemoteException {
            String suppliedToken = config != null ? config.get("dispatcher.remote.token") : null;
            verifyToken(suppliedToken);
            if (!explicitlyAllowedCommands.contains("install")) {
                throw new RemoteException("Remote application installation is disabled by default");
            }
            // Install using the server's own configuration so remote callers cannot overwrite server settings.
            Configuration<String> serverConfig = delegate.getConfiguration() != null
                    ? delegate.getConfiguration()
                    : new Settings();
            delegate.install(serverConfig, list);
        }
    }

    /**
     * Minimal serializable token carrier for remote {@code --import} calls so client-side
     * {@link Settings} secrets are never shipped over RMI.
     */
    static final class RemoteInstallCredentials implements Configuration<String> {
        private static final long serialVersionUID = 1L;
        private final String remoteToken;

        RemoteInstallCredentials(String remoteToken) {
            this.remoteToken = remoteToken != null ? remoteToken : "";
        }

        @Override
        public String get(String property) {
            return "dispatcher.remote.token".equals(property) ? remoteToken : "";
        }

        @Override
        public String getOrDefault(String key, String defaultValue) {
            String val = get(key);
            return val.isEmpty() ? defaultValue : val;
        }

        @Override
        public void set(String property, String value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void setIfAbsent(String key, String value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Set<String> propertyNames() {
            return remoteToken.isEmpty() ? Collections.emptySet() : Set.of("dispatcher.remote.token");
        }

        @Override
        public void remove(String key) {
            throw new UnsupportedOperationException();
        }
    }

    /**
     * Output words.
     */
    @Action(value = "say", description = "Output words", arguments = {
            @Argument(key = "words", description = "What you want to say")
    })
    public String say(String words) {
        return words;
    }

    /**
     * Set system property.
     */
    @Action(value = "set", description = "Set system property", mode = Action.Mode.CLI)
    public String setProperty(String propertyName) {
        if (getContext().getAttribute(propertyName) == null)
            throw new ApplicationRuntimeException("The key " + propertyName + " could not be found in the context.");
        String property = getContext().getAttribute(propertyName).toString();
        propertyName = propertyName.substring(2);
        System.setProperty(propertyName, property);
        return propertyName + ":" + System.getProperty(propertyName);
    }

    /**
     * Print settings.
     */
    @Action(value = "--settings", description = "Print settings", mode = Action.Mode.CLI)
    public StringBuilder settings() {
        String[] names = getConfiguration().propertyNames().toArray(new String[0]);
        Arrays.sort(names);
        StringBuilder settings = new StringBuilder();
        for (String name : names) {
            settings.append(name).append(":").append(getConfiguration().get(name)).append("\n");
        }
        return settings;
    }

    /**
     * Start a default browser to open the specific URL.
     */
    @Action(value = "open", description = "Start a default browser to open the specific URL", options = {
            @Argument(key = "url", description = "URL resource to be downloaded")
    }, mode = Action.Mode.CLI)
    public void open() throws ApplicationException {
        if (getContext().getAttribute("--url") == null) {
            throw new ApplicationException("Invalid URL.");
        }

        final String url = getContext().getAttribute("--url").toString();
        new Thread(new Runnable() {
            /**
             * When an object implementing interface <code>Runnable</code> is used
             * to create a thread, starting the thread causes the object's
             * <code>run</code> method to be called in that separately executing
             * thread.
             * <p>
             * The general contract of the method <code>run</code> is that it may
             * take any action whatsoever.
             *
             * @see Thread#run()
             */
            @Override
            public void run() {
                if (Desktop.isDesktopSupported()) {
                    Desktop desktop = Desktop.getDesktop();
                    try {
                        desktop.browse(new URI(url));
                    } catch (IOException | URISyntaxException e) {
                        logger.log(Level.SEVERE, e.getMessage(), e);
                    }
                }
            }
        }).start();
    }

    /**
     * POJO object generator.
     */
    @Action(value = "generate", description = "POJO object generator",
            options = {
                    @Argument(key = "tables", description = "Table name(s) to be generated"),
                    @Argument(key = "mapping", description = "How the POJO maps to its table: xml (default) or annotation")
            },
            mode = Action.Mode.CLI)
    public void generate() throws ApplicationException {
        // Validate up front, before any interactive prompt.
        MappingMode mappingMode;
        try {
            Object mapping = getContext().getAttribute("--mapping");
            mappingMode = MappingMode.parse(mapping == null ? null : mapping.toString());
        } catch (IllegalArgumentException e) {
            throw new ApplicationRuntimeException(e.getMessage(), e);
        }

        Scanner scanner = new Scanner(System.in);
        String tableNames;
        if (getContext().getAttribute("--tables") == null) {
            System.out.println("To follow up the below steps to generate code for your project. CTRL+C to exit.");

            do {
                System.out.print("Please provide table name(s) to generate POJO code and use the delimiter `;` for multiple items:");
                tableNames = scanner.nextLine();
            } while (tableNames.isBlank());
        } else {
            tableNames = getContext().getAttribute("--tables").toString();
        }
        String appsPackage = getConfiguration().get("default.apps.package");
        if (appsPackage == null || appsPackage.trim().isEmpty()) {
            appsPackage = detectDefaultPackage();
        }

        String defaultPath = "src/main/java/custom/objects";
        if (appsPackage != null && !appsPackage.trim().isEmpty()) {
            if (appsPackage.endsWith(".application")) {
                defaultPath = "src/main/java/" + appsPackage.substring(0, appsPackage.lastIndexOf(".application")).replace('.', '/') + "/objects";
            } else {
                defaultPath = "src/main/java/" + appsPackage.replace('.', '/') + "/objects";
            }
        }

        System.out.print("Please specify the base path to place the Java code files. [" + defaultPath + "]:");
        String basePath = scanner.nextLine();

        scanner.close();

        String driver = getConfiguration().get("driver");
        if (driver.trim().isEmpty())
            throw new ApplicationRuntimeException("Database Connection Driver has not been set in application.properties!");

        int index = -1, length = Type.values().length;
        for (int i = 0; i < length; i++) {
            if (driver.contains(Type.values()[i].name().toLowerCase())) {
                index = i;
                break;
            }
        }

        Generator generator;
        switch (index) {
            case 1:
                generator = new MSSQLGenerator();
                break;
            case 2:
                generator = new SQLiteGenerator();
                break;
            case 3:
                generator = new H2Generator();
                break;
            case 5:
                generator = new PostgreSQLGenerator();
                break;
            default:
                generator = new MySQLGenerator();
                break;
        }

        try {
            String packageName;

            basePath = basePath.isBlank() ? defaultPath : basePath;
            if (basePath.endsWith("/")) {
                generator.setPath(basePath);
            } else {
                generator.setPath(basePath + "/");
            }

            packageName = basePath.replace("src/main/java/", "").replace("/", ".");
            generator.setPackageName(packageName);
            generator.setMappingMode(mappingMode);

            String[] list = tableNames.split(";");
            for (String tableName : list) {
                // Convert to camel case, ignoring a schema-qualifier (e.g. "public.profiles")
                int dot = tableName.lastIndexOf('.');
                String className = StringUtilities.convertToCamelCase(dot >= 0 ? tableName.substring(dot + 1) : tableName);
                generator.create(className, tableName);
                System.out.printf("File(s) for %s has been generated. %n", className);
            }
        } catch (ApplicationException e) {
            logger.log(Level.SEVERE, e.getMessage(), e);
        }
    }

    @Action(value = "maven-wrapper", description = "Extract Maven Wrapper", arguments = {
            @Argument(key = "--jar-file-path", description = "The jar file path which included maven-wrapper.zip"),
            @Argument(key = "--destination-dir", description = "The destination dir ")
    }, mode = Action.Mode.CLI)
    public void extractMavenWrapperFromJar() throws IOException, ApplicationException {
        String jarFilePath;
        String destinationDir;
        if (getContext().getAttribute("--jar-file-path") != null) {
            jarFilePath = getContext().getAttribute("--jar-file-path").toString();
        } else {
            throw new ApplicationException("Missing --jar-file-path. It should point to a jar file of tinystruct framework.");
        }

        if (getContext().getAttribute("--destination-dir") != null) {
            destinationDir = getContext().getAttribute("--destination-dir").toString();
        } else {
            destinationDir = getConfiguration().getOrDefault("system.directory", ".");
        }

        try (JarFile jarFile = new JarFile(jarFilePath)) {
            JarEntry entry = jarFile.getJarEntry("maven-wrapper.zip");  // The path in the JAR

            if (entry != null) {
                File destFile = new File(destinationDir, "maven-wrapper.zip");

                try (InputStream inputStream = jarFile.getInputStream(entry);
                     FileOutputStream outputStream = new FileOutputStream(destFile)) {
                    byte[] buffer = new byte[1024];
                    int length;
                    while ((length = inputStream.read(buffer)) != -1) {
                        outputStream.write(buffer, 0, length);
                    }
                    System.out.println("Maven wrapper ZIP extracted successfully.");
                }
            }
        }
    }

    /**
     * Generate instruction files for AI coding agents (Codex, Cursor, Copilot, Gemini CLI, Claude Code, Kiro, ...)
     * in the project root: AGENTS.md, CLAUDE.md and the tinystruct-patterns skill under .agents/skills and
     * .claude/skills. Existing files are kept unless --force is given.
     */
    @Action(value = "agents", description = "Generate AGENTS.md, CLAUDE.md and the tinystruct skill for AI coding agents", options = {
            @Argument(key = "force", description = "Overwrite existing agent files")
    }, mode = Action.Mode.CLI)
    public String agents() throws ApplicationException {
        boolean force = getContext() != null && getContext().getAttribute("--force") != null;
        try {
            List<Path> created = generateAgentFiles(projectRoot(), force);
            if (created.isEmpty()) {
                // With --force nothing is skipped, so an empty result means the templates are not on the classpath.
                return force || !hasBundledAgentFiles()
                        ? "No bundled agent files were found on the classpath."
                        : "Agent files are already present. Use --force to overwrite them.";
            }

            StringBuilder out = new StringBuilder("Generated agent files:");
            created.forEach(path -> out.append("\n  ").append(path));
            return out.toString();
        } catch (IOException e) {
            throw new ApplicationException("Could not generate agent files: " + e.getMessage(), e);
        }
    }

    /**
     * Run {@link #agents()} silently on every dispatcher start, so a project gets the agent files without asking.
     * Only runs in a directory with a build file, so deployed servers are left alone. Disable with
     * {@code default.generate.agent_files=false} or {@code -Dtinystruct.agent.files=false}.
     */
    private void generateAgentFilesIfMissing() {
        generateAgentFilesIfMissing(projectRoot());
    }

    /**
     * @param root project root
     * @return the files and skill folders created; empty when skipped or nothing was missing
     */
    List<Path> generateAgentFilesIfMissing(Path root) {
        if ("false".equalsIgnoreCase(System.getProperty("tinystruct.agent.files", "").trim())
                || (getConfiguration() != null
                && "false".equalsIgnoreCase(String.valueOf(getConfiguration().get("default.generate.agent_files")).trim())))
            return List.of();

        boolean project = Stream.of("pom.xml", "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts")
                .anyMatch(name -> Files.isRegularFile(root.resolve(name)));
        if (!project) return List.of();

        // The framework's own source tree holds the templates; don't fill it with copies of them.
        if (Files.exists(root.resolve("src/main/resources/" + AGENT_RESOURCES + "AGENTS.md"))) return List.of();

        try {
            return generateAgentFiles(root, false);
        } catch (IOException | RuntimeException e) {
            logger.log(Level.WARNING, "Could not generate agent files in " + root + ": " + e.getMessage(), e);
            return List.of();
        }
    }

    private Path projectRoot() {
        // The working directory, as for bin/dispatcher itself. Not "system.directory": a built
        // application.properties can carry another machine's path in it.
        Path root = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        Path name = root.getFileName();
        return name != null && "bin".equals(name.toString()) && root.getParent() != null ? root.getParent() : root;
    }

    private static final String AGENT_RESOURCES = "META-INF/tinystruct/agents/";
    private static final String AGENT_SKILL = "tinystruct-patterns";
    private static final String AGENT_SKILL_RESOURCES = AGENT_RESOURCES + "skills/" + AGENT_SKILL + "/";

    private static boolean hasBundledAgentFiles() {
        return Dispatcher.class.getClassLoader().getResource(AGENT_RESOURCES + "AGENTS.md") != null;
    }

    /**
     * Write AGENTS.md, CLAUDE.md and the skill into {@code root}.
     *
     * @param root  project root
     * @param force overwrite existing files
     * @return the files and skill folders written, relative to {@code root}
     */
    List<Path> generateAgentFiles(Path root, boolean force) throws IOException {
        List<Path> created = new ArrayList<>();
        ClassLoader loader = Dispatcher.class.getClassLoader();

        for (String name : new String[]{"AGENTS.md", "CLAUDE.md"}) {
            Path target = root.resolve(name);
            if (!force && Files.exists(target)) continue;
            try (InputStream in = loader.getResourceAsStream(AGENT_RESOURCES + name)) {
                if (in == null) continue;
                String content = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
                        .replace("{%VERSION%}", ApplicationManager.VERSION);
                Files.write(target, content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                created.add(root.relativize(target));
            }
        }

        List<String> skillFiles = listAgentSkillFiles(loader);
        for (String location : new String[]{".agents/skills", ".claude/skills"}) {
            Path skillDir = root.resolve(location).resolve(AGENT_SKILL).normalize();
            // The skill is one unit: if the project already has it, leave all of it alone.
            if (!force && Files.exists(skillDir.resolve("SKILL.md"))) continue;

            for (String relative : skillFiles) {
                Path target = skillDir.resolve(relative).normalize();
                if (!target.startsWith(skillDir)) continue;
                try (InputStream in = loader.getResourceAsStream(AGENT_SKILL_RESOURCES + relative)) {
                    if (in == null) continue;
                    Files.createDirectories(target.getParent());
                    Files.copy(in, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
            if (!skillFiles.isEmpty()) created.add(root.relativize(skillDir));
        }

        return created;
    }

    /**
     * List the bundled skill files relative to the skill folder, e.g. SKILL.md and references/routing.md.
     * Works when tinystruct is loaded from its jar and from target/classes.
     */
    private static List<String> listAgentSkillFiles(ClassLoader loader) throws IOException {
        List<String> files = new ArrayList<>();
        URL url = loader.getResource(AGENT_SKILL_RESOURCES + "SKILL.md");
        if (url == null) return files;

        if ("jar".equals(url.getProtocol())) {
            java.net.URLConnection connection = url.openConnection();
            connection.setUseCaches(false);
            if (connection instanceof java.net.JarURLConnection jarConnection) {
                try (JarFile jar = jarConnection.getJarFile()) {
                    Enumeration<JarEntry> entries = jar.entries();
                    while (entries.hasMoreElements()) {
                        JarEntry entry = entries.nextElement();
                        if (!entry.isDirectory() && entry.getName().startsWith(AGENT_SKILL_RESOURCES))
                            files.add(entry.getName().substring(AGENT_SKILL_RESOURCES.length()));
                    }
                }
            }
        } else if ("file".equals(url.getProtocol())) {
            try {
                Path skillDir = Paths.get(url.toURI()).getParent();
                try (Stream<Path> walk = Files.walk(skillDir)) {
                    walk.filter(Files::isRegularFile)
                            .forEach(p -> files.add(skillDir.relativize(p).toString().replace(File.separatorChar, '/')));
                }
            } catch (URISyntaxException e) {
                throw new IOException(e.getMessage(), e);
            }
        }

        return files;
    }

    /**
     * Print logo.
     */
    @Action(value = "--logo", description = "Print logo", mode = Action.Mode.CLI)
    public String logo() {
        return "\n"
                + "  _/  '         _ _/  _     _ _/   \n"
                + "  /  /  /) (/ _)  /  /  (/ (  /  "
                + this.color(ApplicationManager.VERSION, FORE_COLOR.green) + "  \n"
                + "           /                       \n";
    }

    public String color(Object s, int color) {
        if (!virtualTerminal && Platform.isWindows() && Platform.isJnaAvailable()) {
            Kernel32.INSTANCE.SetConsoleMode(Kernel32.INSTANCE.GetStdHandle(-11), Kernel32.ENABLE_VIRTUAL_TERMINAL_PROCESSING);
            virtualTerminal = true;
        }

        return "\u001b[" + color + "m" + s + "\u001b[0m";
    }

    /**
     * Print version.
     */
    @Action(value = "--version", description = "Print version", mode = Action.Mode.CLI)
    @Override
    public String version() {
        return String.format("Dispatcher (cli) (built on %sinystruct-%s) %nCopyright (c) 2013-%s James M. ZHOU", this.color("t", FORE_COLOR.blue), ApplicationManager.VERSION, LocalDate.now().getYear());
    }

    @Action(value = "--help", description = "Print help information", mode = Action.Mode.CLI)
    @Override
    public String help() {
        StringBuilder builder = new StringBuilder("Usage: bin" + File.separator + "dispatcher COMMAND [OPTIONS]\n");

        StringBuilder commands = new StringBuilder("Commands: \n");
        StringBuilder options = new StringBuilder("Options: \n");
        StringBuilder examples = new StringBuilder("Example(s): \n");
        int length = examples.length();
        int optionsLength = options.length();
        // Aggregate command lines from all applications. Each app now provides
        Map<String, Map<Action.Mode, CommandLine>> combined = new LinkedHashMap<>();
        Collection<Application> apps = ApplicationManager.list();
        for (Application app : apps) {
            Map<String, Map<Action.Mode, CommandLine>> appCommands = app.getCommandLines();
            if (appCommands == null) continue;
            for (Map.Entry<String, Map<Action.Mode, CommandLine>> e : appCommands.entrySet()) {
                combined.computeIfAbsent(e.getKey(), k -> new LinkedHashMap<>()).putAll(e.getValue());
            }
        }

        OptionalInt longSizeCommand = combined.keySet().stream().mapToInt(String::length).max();
        int max = longSizeCommand.orElse(0);

        // Determine requested mode from context; include both DEFAULT and requested mode entries
        final Action.Mode requestedMode;
        {
            Action.Mode _rm = null;
            if (getContext() != null && getContext().getAttribute("--mode") != null) {
                Object modeAttr = getContext().getAttribute("--mode");
                if (modeAttr instanceof String) {
                    String mode = ((String) modeAttr).trim();
                    if (!mode.isEmpty()) {
                        try {
                            Action.Mode resolved = Action.Mode.fromName(mode);
                            if (resolved != null) _rm = resolved;
                            else {
                                try {
                                    _rm = Action.Mode.valueOf(mode.toUpperCase(Locale.ROOT));
                                } catch (IllegalArgumentException ignored) {
                                }
                            }
                        } catch (IllegalArgumentException ignored) {
                        }
                    }
                }
            }
            requestedMode = _rm;
        }

        // Build a mapping from CommandLine -> set of modes it belongs to (DEFAULT or explicit suffix)
        Map<CommandLine, Set<String>> modesByCommand = new LinkedHashMap<>();
        for (Map.Entry<String, Map<Action.Mode, CommandLine>> e : combined.entrySet()) {
            Map<Action.Mode, CommandLine> modes = e.getValue();
            for (Map.Entry<Action.Mode, CommandLine> me : modes.entrySet()) {
                Action.Mode m = me.getKey();
                CommandLine cli = me.getValue();
                String modeName = m == null ? "DEFAULT" : m.name();
                modesByCommand.computeIfAbsent(cli, k -> new LinkedHashSet<>()).add(modeName);
            }
        }

        // Filter command lines: include when no mode requested, or when the command is DEFAULT or matches requested mode
        List<CommandLine> curated = modesByCommand.entrySet().stream()
                .filter(entry -> {
                    if (requestedMode == null) return true;
                    Set<String> modes = entry.getValue();
                    return modes.contains("DEFAULT") || modes.contains(requestedMode.name());
                })
                .map(Map.Entry::getKey)
                .distinct()
                .sorted()
                .toList();

        curated.forEach(commandLine -> {
            String command = commandLine.getCommand();
            String description = commandLine.getDescription();
            String example = commandLine.getExample();
            if (command.startsWith("--")) {
//                    options.append("\t").append(StringUtilities.rightPadding(command, max, ' ')).append("\t").append(description).append("\n");
            } else if (command.isEmpty()) {
                builder.append(description).append("\n");
                commandLine.getOptions().forEach(option -> {
                    options.append("\t").append(StringUtilities.rightPadding(option.getKey(), max, ' ')).append("\t").append(option.getDescription()).append("\n");
                });
            } else {
                commands.append("\t").append(StringUtilities.rightPadding(command, max, ' ')).append("\t").append(description).append("\n");
            }

            if (example != null && !example.isEmpty()) {
                examples.append(example).append("\n");
            }
        });

        builder.append(commands).append("\n");
        if (optionsLength < options.length())
            builder.append(options).append("\n");

        if (length < examples.length())
            builder.append(examples);

        builder.append("\nRun 'bin").append(File.separator).append("dispatcher COMMAND --help' for more information on a command.");
        return builder.toString();
    }

    private String detectDefaultPackage() {
        String rootPath = "src/main/java";
        File root = new File(rootPath);
        if (!root.exists() || !root.isDirectory()) {
            return "custom";
        }

        return findPackage(root, "");
    }

    private String findPackage(File root, String currentPackage) {
        File[] files = root.listFiles();
        if (files == null) return null;

        for (File f : files) {
            if (f.isFile() && f.getName().endsWith(".java")) {
                return currentPackage;
            }
        }

        for (File f : files) {
            if (f.isDirectory()) {
                if (f.getName().equals("org") && currentPackage.isEmpty()) {
                    // Try to find other packages first before settling for 'org'
                    File[] siblings = root.listFiles(File::isDirectory);
                    if (siblings != null && siblings.length > 1) {
                        for (File s : siblings) {
                            if (!s.getName().equals("org")) {
                                String found = findPackage(s, s.getName());
                                if (found != null) return found;
                            }
                        }
                    }
                }
                String p = currentPackage.isEmpty() ? f.getName() : currentPackage + "." + f.getName();
                String found = findPackage(f, p);
                if (found != null) return found;
            }
        }
        return null;
    }

    static class FORE_COLOR {
        public static final int black = 30;
        public static final int red = 31;
        public static final int green = 32;
        public static final int yellow = 33;
        public static final int blue = 34;
        public static final int magenta = 35;
        public static final int cyan = 36;
        public static final int white = 37;
    }

    static class BACKGROUND_COLOR {
        public static final int black = 40;
        public static final int red = 41;
        public static final int green = 42;
        public static final int yellow = 43;
        public static final int blue = 44;
        public static final int magenta = 45;
        public static final int cyan = 46;
        public static final int white = 47;
    }

}