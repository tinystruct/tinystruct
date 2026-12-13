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
package org.tinystruct;

import org.tinystruct.application.*;
import org.tinystruct.system.AnnotationProcessor;
import org.tinystruct.system.ApplicationManager;
import org.tinystruct.system.annotation.Action.Mode;
import org.tinystruct.system.Configuration;
import org.tinystruct.system.Language;
import org.tinystruct.system.Resource;
import org.tinystruct.system.cli.CommandLine;
import org.tinystruct.system.template.DefaultTemplate;
import org.tinystruct.system.template.PlainText;
import org.tinystruct.system.template.variable.HtmlVariable;
import org.tinystruct.system.template.variable.ObjectVariable;
import org.tinystruct.system.template.variable.StringVariable;
import org.tinystruct.system.template.variable.Variable;
import org.tinystruct.system.util.StringUtilities;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static org.tinystruct.http.Constants.HTTP_HOST;

/**
 * AbstractApplication provides some common methods for a standard
 * {link:Application}.
 *
 * @author James Zhou
 */
public abstract class AbstractApplication implements Application, Cloneable {

    /**
     * Application instances container.
     */
    private static final Container CONTAINER = Container.getInstance();

    /**
     * Cache of parsed {@link Locale} instances keyed by locale string (e.g. {@code "en_US"}).
     */
    private static final ConcurrentHashMap<String, Locale> LOCALE_CACHE = new ConcurrentHashMap<>();

    /**
     * Maximum number of entries in {@link #LOCALE_CACHE}; locales beyond it are built but not cached.
     */
    private static final int LOCALE_CACHE_LIMIT = 64;

    /**
     * Classpath resource containing build-generated application version numbers.
     */
    public static final String APPLICATION_VERSIONS_RESOURCE = "META-INF/tinystruct-versions.properties";

    /**
     * Auto-generated version mappings, cached per class loader so that applications
     * deployed in separate loaders (e.g. multiple webapps in one container) each see
     * their own resources. Weak keys let unloaded class loaders be collected.
     */
    private static final Map<ClassLoader, Properties> APPLICATION_VERSIONS = new WeakHashMap<>();

    /**
     * Collection of command line grouped by modes.
     */
    protected Map<String, Map<Mode, CommandLine>> commandLines;

    /**
     * Registry for actions associated with the application
     */
    private final ActionRegistry actionRegistry = ActionRegistry.getInstance();

    /**
     * The name of the template
     */
    private String templateName;

    /**
     * Class simple name
     */
    private final String name;

    /**
     * Context of application
     */
    protected ThreadLocal<Context> threadLocalContext = ThreadLocal.withInitial(() -> null);

    /**
     * Configuration
     */
    private Configuration<String> config;

    /**
     * Output string
     */
    private String output;

    /**
     * Template required by default
     */
    private boolean templateRequired = true;

    /**
     * Whether requests may run on this single instance instead of a per-session clone.
     * Off by default; see {@link #setSharedInstance(boolean)}.
     */
    private boolean sharedInstance = false;

    /**
     * Locale information
     */
    private Locale locale;

    /**
     * Cached string representation of {@link #locale} for fast equality checks.
     */
    private String localeName;

    /**
     * Abstract application constructor.
     */
    public AbstractApplication() {
        this.name = getClass().getName();
        this.templateName = this.name.substring(this.name.lastIndexOf('.') + 1);
        this.commandLines = new HashMap<>();
    }

    /**
     * Return if template is required or not.
     *
     * @return templateRequired boolean
     */
    @Override
    public boolean isTemplateRequired() {
        return templateRequired;
    }

    /**
     * Set template to be required or not.
     *
     * @param templateRequired boolean
     */
    public void setTemplateRequired(boolean templateRequired) {
        this.templateRequired = templateRequired;
    }

    /**
     * Lets requests run on this one instance instead of a clone cached per session and language.
     * <p>
     * It only takes effect when {@link #setTemplateRequired(boolean) templateRequired} is
     * {@code false} and the request uses this application's own locale; other requests still get a
     * clone. Skipping the clone saves an allocation and a shared-cache lookup per request, but every
     * user and thread then shares this instance's fields. Enable it only when the application keeps
     * no per-request or per-user state in fields: read request data from {@link #getContext()}, which
     * is thread-local, and keep anything else in the session or a thread-safe structure.
     *
     * @param sharedInstance {@code true} to run requests on this instance
     */
    public void setSharedInstance(boolean sharedInstance) {
        this.sharedInstance = sharedInstance;
    }

    /**
     * Returns whether requests may run on this instance instead of a per-session clone.
     *
     * @return {@code true} if enabled with {@link #setSharedInstance(boolean)}
     */
    public boolean isSharedInstance() {
        return sharedInstance;
    }

    /**
     * Whether the current request can run on this instance without a per-session clone.
     */
    private boolean runsOnSharedInstance(String language) {
        return this.sharedInstance && !this.templateRequired && isMatchingLocale(language);
    }

    /**
     * Set template name.
     *
     * @param templateName template name
     */
    public void setTemplateName(String templateName) {
        this.templateName = templateName;
    }

    /**
     * Initializes the application with the provided context.
     *
     * @param context The context to initialize the application.
     */
    @Override
    public void init(Context context) {
        this.setContext(context);
        String language = resolveLanguage(context);
        /*
         * Opt-in fast path (setSharedInstance(true)) for stateless applications using their own
         * locale: the request context is already in threadLocalContext, so the per-session clone
         * and its entry in the shared Container are skipped.
         */
        if (runsOnSharedInstance(language)) {
            return;
        }
        // Unique key for the instance based on context, language, and name
        String key = context.getId() + language + File.separatorChar + this.getName();

        Application existing = CONTAINER.get(key);
        if (existing == null) {
            try {
                // Clone the current instance and set the locale
                Application clone = (Application) this.clone();
                // Initialize the context
                clone.setContext(context).setLocale(language);
                CONTAINER.put(key, clone);
            } catch (CloneNotSupportedException e) {
                // Handle clone not supported exception
                throw new ApplicationRuntimeException(e.toString(), e.getCause());
            }
        } else {
            // If the instance already exists in the container, update its locale
            existing.setContext(context).setLocale(language);
        }
    }

    /**
     * Checks whether the resolved request language matches this application's configured locale
     * (or is unspecified), allowing stateless requests to reuse the shared instance directly.
     *
     * @param language the resolved language code for the current request
     * @return {@code true} if no locale-specific clone is needed
     */
    private boolean isMatchingLocale(String language) {
        return language == null || language.isEmpty() || language.equals(this.localeName);
    }

    /**
     * Returns the language for a context. A language taken from the context must be one the
     * framework supports, otherwise the default is used, so clients cannot mint arbitrary
     * container keys.
     */
    private String resolveLanguage(Context context) {
        Object requested = context.getAttribute(LANGUAGE);
        if (requested != null) {
            // Return the canonical spelling so letter-case variants share one key.
            for (Language language : Language.values()) {
                if (language.name().equalsIgnoreCase(requested.toString())) {
                    return language.name();
                }
            }
        }
        return config.get(DEFAULT_LANGUAGE);
    }

    /**
     * Creates and returns an instance of the application based on the context ID.
     *
     * @param context The context for which to retrieve the application instance.
     * @return The application instance.
     */
    @Override
    public Application getInstance(Context context) {
        String language = resolveLanguage(context);
        // Mirrors init(Context): a shared-instance request runs on this instance directly.
        if (runsOnSharedInstance(language)) {
            return this;
        }

        // Retrieve the instance from the container based on context, language, and name
        return CONTAINER.get(context.getId() + language + File.separatorChar + this.getName());
    }

    /**
     * Sets the action for the given path and associates it with the provided action
     * object.
     *
     * @param path     The path for which to set the action.
     * @param function The action method name to be associated with the path for dynamic registration.
     */
    @Override
    public void setAction(String path, String function) {
        // Set the action in the action registry
        this.actionRegistry.set(this, path, function);
    }

    /**
     * Sets the template for the class and returns the parsed result.
     *
     * @param template The template to be set.
     * @return The parsed result of the template.
     * @throws ApplicationException If there is an issue parsing the template.
     */
    @Override
    public String setTemplate(Template template) throws ApplicationException {
        // When the template has not been disabled or the locale does not match.
        return template.parse();
    }

    /**
     * Gets the configuration for the class.
     *
     * @return The configuration for the class.
     */
    @Override
    public Configuration<String> getConfiguration() {
        return this.config;
    }

    /**
     * Sets the configuration for the class.
     *
     * @param config The configuration to be set.
     */
    @Override
    public void setConfiguration(Configuration<String> config) {
        // Set specific configuration values
        config.set(CLSID, this.name);
        config.set(DEFAULT_LANGUAGE, "zh_CN");
        config.set(LANGUAGE, config.get(DEFAULT_LANGUAGE));
        config.set(CHARSET, "utf-8");
        config.set(DEFAULT_BASE_URL, config.getOrDefault(DEFAULT_BASE_URL, "/?q="));

        // Set locale and assign the configuration
        this.setLocale(config.get(DEFAULT_LANGUAGE));
        this.config = config;

        // Initialize only once
        this.init();

        AnnotationProcessor annotationProcessor = new AnnotationProcessor(this);
        annotationProcessor.processActionAnnotations();
    }

    /**
     * Gets the name of the class.
     *
     * @return The name of the class.
     */
    @Override
    public String getName() {
        return this.name;
    }

    /**
     * Invokes an action with the given path.
     *
     * @param path The path of the action to invoke.
     * @return The result of invoking the action.
     * @throws ApplicationException If there is an issue invoking the action.
     */
    @Override
    public Object invoke(String path) throws ApplicationException {
        return this.invoke(path, null);
    }

    /**
     * Invokes an action with the given path and parameters.
     *
     * @param path       The path of the action to invoke.
     * @param parameters The parameters to be passed to the action.
     * @return The result of invoking the action.
     * @throws ApplicationException If there is an issue invoking the action.
     */
    @Override
    public Object invoke(String path, Object[] parameters) throws ApplicationException {
        // Get the action from the registry based on path
        Action action = this.actionRegistry.getAction(path);
        if (action == null)
            throw new ApplicationException("Action " + path + " path does not registered.");

        // Execute the action with or without parameters
        if (parameters == null) {
            return action.execute();
        }

        return action.execute(parameters);
    }

    /**
     * Retrieves the context of the request.
     *
     * @return the context of the request
     */
    @Override
    public Context getContext() {
        return this.threadLocalContext.get();
    }

    /**
     * Sets a variable with a given name and value.
     *
     * @param name  the name of the variable
     * @param value the value of the variable
     */
    public void setVariable(String name, String value) {
        this.setVariable(name, value, true);
    }

    /**
     * Sets a variable with a given name and value, optionally overwriting an
     * existing variable.
     *
     * @param name  the name of the variable
     * @param value the value of the variable
     * @param force whether to overwrite an existing variable
     */
    public void setVariable(String name, String value, boolean force) {
        if (value == null)
            value = "";
        StringVariable variable = new StringVariable(name, value);
        this.setVariable(variable, force);
    }

    /**
     * Sets a variable with a given name and value, optionally overwriting an
     * existing variable.
     *
     * @param variable the variable to set
     * @param force    whether to overwrite an existing variable
     */
    public void setVariable(Variable<?> variable, boolean force) {
        Variables.getInstance(getLocale().toString()).setVariable(variable, force);
    }

    /**
     * Retrieves a variable with a given name.
     *
     * @param variable the name of the variable to retrieve
     * @return the variable with the given name
     */
    public Variable<?> getVariable(String variable) {
        return Variables.getInstance(getLocale().toString()).getVariable(variable);
    }

    /**
     * Sets a shared variable with a given name and value.
     *
     * @param name  the name of the shared variable
     * @param value the value of the shared variable
     */
    public void setSharedVariable(String name, String value) {
        this.setSharedVariable(name, value, getLocale().toString());
    }

    /**
     * Sets a shared variable with a given name, value and locale.
     *
     * @param name   the name of the shared variable
     * @param value  the value of the shared variable
     * @param locale the value of the locale
     */
    public void setSharedVariable(String name, String value, String locale) {
        SharedVariables.getInstance(locale).setVariable(new StringVariable(name, value), true);
    }

    /**
     * Sets the text of a field with a given name and locale.
     *
     * @param fieldName the name of the field
     * @param locale    the locale for which to retrieve the text
     * @return the text of the field for the given locale
     */
    public String setText(String fieldName, Locale locale) {
        String text = this.getProperty(fieldName, locale);
        // Resource bundle text is authored by the application, so it is trusted markup.
        Variables.getInstance(locale.toString()).setVariable(new HtmlVariable(fieldName, text), false);
        return text;
    }

    /**
     * Sets the text of a field with a given name.
     *
     * @param fieldName the name of the field
     * @return the text of the field for the default locale
     */
    public String setText(String fieldName) {
        String text = this.getProperty(fieldName);
        Variables.getInstance(locale.toString()).setVariable(new HtmlVariable(fieldName, text), false);
        return text;
    }

    /**
     * Sets the text of a field with a given name and arguments.
     *
     * @param fieldName the name of the field
     * @param args      the arguments to use for formatting the text
     * @return the text of the field for the default locale
     */
    public String setText(String fieldName, Object... args) {
        String text = String.format(this.getProperty(fieldName), args);
        // The format string is trusted, but the arguments may be user-supplied, so escape the
        // rendered copy and keep the raw text for the return value.
        Object[] escaped = new Object[args.length];
        for (int i = 0; i < args.length; i++) {
            escaped[i] = args[i] instanceof CharSequence
                    ? StringUtilities.htmlSpecialChars(args[i].toString()) : args[i];
        }
        String safeText = String.format(this.getProperty(fieldName), escaped);
        Variables.getInstance(locale.toString()).setVariable(new HtmlVariable(fieldName, safeText), true);
        return text;
    }

    /**
     * Get a link.
     *
     * @param path path
     * @return link string
     */
    public String getLink(String path) {
        return this.getLink(path, getLocale());
    }

    /**
     * Get a link with language.
     *
     * @param path   path
     * @param locale locale
     * @return link string
     */
    public String getLink(String path, Locale locale) {
        String baseUrl;
        if (this.getContext() != null && this.getContext().getAttribute(HTTP_HOST) != null) {
            baseUrl = this.getContext().getAttribute(HTTP_HOST).toString();
        } else {
            baseUrl = this.config.get(DEFAULT_BASE_URL);
        }

        if (actionRegistry.validate(path)) {
            if (locale != null) {
                return baseUrl + path + "&lang=" + locale.toLanguageTag();
            } else {
                return baseUrl + path;
            }
        }
        return "#";
    }

    /**
     * Get the specific configuration with property name.
     *
     * @param propertyName property name
     * @return A string value of the property
     */
    public String getConfiguration(String propertyName) {
        return this.config.get(propertyName);
    }

    /**
     * Retrieves the value of a property from a resource bundle file.
     *
     * @param propertyName the name of the property to retrieve
     * @return the value of the property
     */
    public String getProperty(String propertyName) {
        // Get the resource bundle for the default locale
        Resource resource = Resource.getInstance(getLocale());
        // Retrieve the value of the property from the resource bundle
        return resource.getLocaleString(propertyName);
    }

    /**
     * Retrieves the value of a property from a resource bundle file for a specified
     * locale.
     *
     * @param propertyName the name of the property to retrieve
     * @param locale       the locale for which to retrieve the property
     * @return the value of the property for the specified locale
     */
    public String getProperty(String propertyName, Locale locale) {
        // Get the resource bundle for the specified locale
        Resource resource = Resource.getInstance(locale);
        // Retrieve the value of the property from the resource bundle
        return resource.getLocaleString(propertyName);
    }

    /**
     * Get current locale setting.
     *
     * @return locale
     */
    @Override
    public Locale getLocale() {
        return this.locale;
    }

    /**
     * Sets the locale of the context.
     *
     * @param locale the locale to set
     */
    public void setLocale(String locale) {
        /*
         * Reuse cached Locale instances to avoid repeated regex split("_") and Locale.Builder
         * allocations on every request.
         */
        Locale cached = LOCALE_CACHE.get(locale);
        if (cached == null) {
            String[] local = locale.split("_");
            Locale.Builder builder = new Locale.Builder().setLanguage(local[0]);
            if (local.length > 1) {
                builder.setRegion(local[1]);
            }
            if (local.length > 2) {
                builder.setVariant(local[2]);
            }
            cached = builder.build();
            // setLocale(String) is public, so bound the cache against arbitrary input.
            if (LOCALE_CACHE.size() < LOCALE_CACHE_LIMIT) {
                LOCALE_CACHE.putIfAbsent(locale, cached);
            }
        }
        this.setLocale(cached);
    }

    /**
     * Sets the locale of the context.
     *
     * @param locale the locale to set
     */
    public void setLocale(Locale locale) {
        this.locale = locale;
        this.localeName = locale != null ? locale.toString() : null;

        // Set for every application: one with templateRequired == false may still render a
        // template now and then, and templateRequired can change after the locale was set.
        if (locale != null) {
            this.setVariable(LANGUAGE_CODE, locale.getLanguage());
            this.setVariable(LANGUAGE, this.localeName);
            this.setVariable(LANGUAGE_TAG, locale.toLanguageTag());
            this.setVariable(new ObjectVariable("locale", locale), true);
        }
    }

    /**
     * Returns a string representation of the application or renders its template output.
     *
     * @return a string representation of the application
     */
    @Override
    public String toString() {
        if (!this.templateRequired)
            return this.name + "@" + Integer.toHexString(hashCode());

        InputStream in = null;
        String templatePath = "UNKNOWN";
        Locale locale = this.getLocale();
        if (locale != null) {
            templatePath = "themes/" + this.templateName + "_" + locale + ".view";
            in = getResourceAsStream(templatePath);
        }

        if (null == in) {
            templatePath = "themes/" + this.templateName + ".view";
            in = getResourceAsStream(templatePath);
        }

        if (null != in) {
            try (InputStream stream = in) {
                if (locale != null) {
                    return this.setTemplate(
                            new DefaultTemplate(this, stream, Variables.getInstance(locale.toString()).getVariables()));
                } else {
                    return this.setTemplate(new DefaultTemplate(this, stream));
                }
            } catch (ApplicationException | IOException e) {
                throw new ApplicationRuntimeException(e.getMessage(), e);
            }
        } else {
            if (this.output != null && !this.output.trim().isEmpty()) {
                try {
                    String output;
                    if (locale != null) {
                        output = this.setTemplate(new PlainText(this, this.output,
                                Variables.getInstance(locale.toString()).getVariables()));
                    } else {
                        output = this.setTemplate(new PlainText(this, this.output));
                    }

                    return output.replace("[%", "").replace("%]", "");
                } catch (ApplicationException e) {
                    throw new ApplicationRuntimeException(e.getMessage(), e);
                }
            }
        }

        throw new ApplicationRuntimeException("The template " + templatePath
                + " could not be found and the output has not been set. Reminder: If you don't need a template for this application, please setTemplateRequired(false) in init();");
    }

    private InputStream getResourceAsStream(String path) {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        InputStream in = null;
        if (loader != null) {
            in = loader.getResourceAsStream(path);
        }
        if (in == null) {
            loader = getClass().getClassLoader();
            if (loader != null) {
                in = loader.getResourceAsStream(path);
            }
        }
        if (in == null) {
            in = ClassLoader.getSystemResourceAsStream(path);
        }
        return in;
    }

    /**
     * Implements runnable interface.
     */
    public void run() {
    }

    /**
     * Generates a help message for the command dispatcher.
     *
     * @return a String containing the help message
     */
    @org.tinystruct.system.annotation.Action(value = "--help", description = "Print help information")
    @Override
    public String help() {
        // Create a StringBuilder to hold the help message
        StringBuilder builder = new StringBuilder("Usage: bin" + File.separator + "dispatcher COMMAND [OPTIONS]\n");

        // Create two StringBuilder objects to hold the commands and options
        StringBuilder commands = new StringBuilder("Commands: \n");
        StringBuilder options = new StringBuilder("Options: \n");
        StringBuilder examples = new StringBuilder("Example(s): \n");
        int length = examples.length();
        int optionsLength = options.length();

        // Aggregate nested command lines map (commandName -> Map<Mode, CommandLine>)
        Map<String, Map<Mode, CommandLine>> combined = this.commandLines;

        // Find the maximum length of the command names
        OptionalInt longSizeCommand = combined.keySet().stream().mapToInt(String::length).max();
        int max = longSizeCommand.orElse(0);

        // Build a mapping from CommandLine -> set of modes it belongs to
        Map<CommandLine, Set<String>> modesByCommand = new LinkedHashMap<>();
        for (Map.Entry<String, Map<Mode, CommandLine>> e : combined.entrySet()) {
            Map<Mode, CommandLine> modes = e.getValue();
            if (modes == null)
                continue;
            for (Map.Entry<Mode, CommandLine> me : modes.entrySet()) {
                Mode m = me.getKey();
                CommandLine cli = me.getValue();
                String modeName = m == null ? "DEFAULT" : m.name();
                modesByCommand.computeIfAbsent(cli, k -> new LinkedHashSet<>()).add(modeName);
            }
        }

        List<CommandLine> toShow = modesByCommand.keySet().stream()
                .distinct()
                .sorted()
                .toList();

        toShow.forEach(commandLine -> {
            String command = commandLine.getCommand();
            String description = commandLine.getDescription();
            String example = commandLine.getExample();
            Set<String> modes = modesByCommand.getOrDefault(commandLine, Collections.singleton("DEFAULT"));
            String modeLabel = "";
            if (!(modes.size() == 1 && modes.contains("DEFAULT"))) {
                modeLabel = " (modes: " + String.join(", ", modes) + ")";
            }

            if (command.startsWith("--")) {
                options.append("\t").append(StringUtilities.rightPadding(command, max, ' ')).append("\t")
                        .append(description).append("\n");
                // include option details if available
                if (commandLine.getOptions() != null) {
                    commandLine.getOptions()
                            .forEach(option -> options.append("\t\t")
                                    .append(StringUtilities.rightPadding(option.getKey(), max, ' ')).append("\t")
                                    .append(option.getDescription()).append("\n"));
                }
            } else if (command.isEmpty()) {
                builder.append(description).append("\n");
                if (commandLine.getOptions() != null) {
                    commandLine.getOptions()
                            .forEach(option -> options.append("\t")
                                    .append(StringUtilities.rightPadding(option.getKey(), max, ' ')).append("\t")
                                    .append(option.getDescription()).append("\n"));
                }
            } else {
                commands.append("\t").append(StringUtilities.rightPadding(command, max, ' ')).append("\t")
                        .append(description).append(modeLabel).append("\n");
            }

            if (example != null && !example.isEmpty()) {
                examples.append(example).append("\n");
            }
        });

        // Add the commands and options to the StringBuilder
        builder.append(commands).append("\n");
        if (optionsLength < options.length())
            builder.append(options);

        if (length < examples.length())
            builder.append(examples);

        // Return the help message as a String
        return builder.toString();
    }

    /**
     * Set context for the application.
     *
     * @param context A context to be set
     */
    @Override
    public Application setContext(Context context) {
        threadLocalContext.set(context);
        return this;
    }

    public void setOutput(String output) {
        this.output = output;
    }

    /**
     * Retrieves the command line arguments and their corresponding
     * CommandLine objects stored in a Map object.
     *
     * @return a Map object containing the command line arguments and their
     * corresponding CommandLine objects
     */
    @Override
    public Map<String, Map<Mode, CommandLine>> getCommandLines() {
        return this.commandLines;
    }

    /**
     * Return the version of this application.
     * <p>
     * Resolution order:
     * <ol>
     *     <li>Auto-incrementing build version from {@value #APPLICATION_VERSIONS_RESOURCE}</li>
     *     <li>JAR manifest {@code Implementation-Version} of the application's package</li>
     *     <li>{@link ApplicationManager#VERSION}</li>
     * </ol>
     * The first source is only populated for projects that run the {@code generate-versions}
     * Dispatcher command at build time (tinystruct does). An application in a project that
     * does not, and whose jar has no {@code Implementation-Version}, reports the
     * <em>framework</em> version. Override this method if that is not what you want.
     *
     * @return non-null version string
     */
    @Override
    public String version() {
        return resolveVersion(getClass(), getApplicationVersions(getClass()));
    }

    static String resolveVersion(Class<?> appClass, Properties versions) {
        if (versions != null) {
            String autoVersion = versions.getProperty(appClass.getName());
            if (autoVersion != null && !autoVersion.isBlank()) {
                return autoVersion.trim();
            }
        }
        Package pkg = appClass.getPackage();
        if (pkg != null) {
            String implVersion = pkg.getImplementationVersion();
            if (implVersion != null && !implVersion.isBlank()) {
                return implVersion.trim();
            }
        }
        return ApplicationManager.VERSION;
    }

    private static Properties getApplicationVersions(Class<?> appClass) {
        // Use the loader that defined the application, so it sees the resource from its own jar
        ClassLoader loader = appClass.getClassLoader();
        if (loader == null) {
            loader = Thread.currentThread().getContextClassLoader();
        }
        if (loader == null) {
            loader = ClassLoader.getSystemClassLoader();
        }
        synchronized (APPLICATION_VERSIONS) {
            return APPLICATION_VERSIONS.computeIfAbsent(loader, AbstractApplication::loadApplicationVersions);
        }
    }

    static Properties loadApplicationVersions(ClassLoader loader) {
        Properties merged = new Properties();
        if (loader == null) {
            return merged;
        }
        try {
            Enumeration<URL> resources = loader.getResources(APPLICATION_VERSIONS_RESOURCE);
            while (resources.hasMoreElements()) {
                URL url = resources.nextElement();
                try (InputStream in = url.openStream();
                     InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                    Properties props = new Properties();
                    props.load(reader);
                    merged.putAll(props);
                } catch (IOException ignored) {
                    // Skip unreadable version manifest entries
                }
            }
        } catch (IOException ignored) {
            // Fall back to manifest/framework version
        }
        return merged;
    }

    @Override
    public void destroy() {
        threadLocalContext.remove();
    }
}