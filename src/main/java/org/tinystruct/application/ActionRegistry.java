package org.tinystruct.application;

import org.tinystruct.Application;
import org.tinystruct.ApplicationRuntimeException;
import org.tinystruct.data.component.Cache;
import org.tinystruct.http.Request;
import org.tinystruct.http.Response;
import org.tinystruct.system.annotation.Action.Mode;
import org.tinystruct.system.cli.CommandLine;
import org.tinystruct.system.util.StringUtilities;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The ActionRegistry class is responsible for managing and mapping
 * actions/methods to their corresponding URL patterns.
 */
public final class ActionRegistry {

    // Map to store pattern groups. Each list is copy-on-write: dispatch reads it on every request
    // without locking, and it is only written while actions are being registered.
    private static final Map<String, List<Action>> patternGroups = new ConcurrentHashMap<>();
    // Map to store URL patterns and their corresponding CommandLine objects per Mode
    private static final Map<String, Map<Mode, CommandLine>> commands = new ConcurrentHashMap<>();
    // Map of type patterns for URL parameter matching
    private static final Map<Class<?>, PatternPriority> TYPE_PATTERNS = new HashMap<>();
    private final Set<String> paths = ConcurrentHashMap.newKeySet();

    static {
        // Initialize the type pattern mappings
        TYPE_PATTERNS.put(Integer.TYPE, new PatternPriority("-?\\d+", 2));
        TYPE_PATTERNS.put(Integer.class, new PatternPriority("-?\\d+", 2));
        TYPE_PATTERNS.put(Long.TYPE, new PatternPriority("-?\\d+", 2));
        TYPE_PATTERNS.put(Long.class, new PatternPriority("-?\\d+", 2));
        TYPE_PATTERNS.put(Float.TYPE, new PatternPriority("-?\\d+(\\.\\d+)?", 3));
        TYPE_PATTERNS.put(Float.class, new PatternPriority("-?\\d+(\\.\\d+)?", 3));
        TYPE_PATTERNS.put(Double.TYPE, new PatternPriority("-?\\d+(\\.\\d+)?", 3));
        TYPE_PATTERNS.put(Double.class, new PatternPriority("-?\\d+(\\.\\d+)?", 3));
        TYPE_PATTERNS.put(Short.TYPE, new PatternPriority("-?\\d+", 2));
        TYPE_PATTERNS.put(Short.class, new PatternPriority("-?\\d+", 2));
        TYPE_PATTERNS.put(Byte.TYPE, new PatternPriority("\\d+", 2));
        TYPE_PATTERNS.put(Byte.class, new PatternPriority("\\d+", 2));
        TYPE_PATTERNS.put(Boolean.TYPE, new PatternPriority("true|false", 3));
        TYPE_PATTERNS.put(Boolean.class, new PatternPriority("true|false", 3));
        TYPE_PATTERNS.put(Character.TYPE, new PatternPriority(".{1}", 1));
        TYPE_PATTERNS.put(Character.class, new PatternPriority(".{1}", 1));
        TYPE_PATTERNS.put(String.class, new PatternPriority("[^/]+", 1));
    }

    // Private constructor to enforce singleton pattern
    private ActionRegistry() {
    }

    /**
     * Get an instance of the ActionRegistry (Singleton pattern).
     *
     * @return ActionRegistry instance
     */
    public static ActionRegistry getInstance() {
        return SingletonHolder.INSTANCE;
    }

    /**
     * Register a method with a specific URL pattern.
     *
     * @param app        The Application instance
     * @param path       The URL pattern
     * @param methodName The method name
     */
    public void set(final Application app, final String path, final String methodName) {
        this.set(app, path, methodName, Mode.DEFAULT);
    }

    /**
     * Register a method with a specific URL pattern.
     *
     * @param app    The Application instance
     * @param path   The URL pattern
     * @param method The method
     */
    public void set(final Application app, final String path, final Method method) {
        this.set(app, path, method, Mode.DEFAULT);
    }

    /**
     * Register a method with a specific URL pattern and method name.
     *
     * @param app        The Application instance
     * @param path       The URL pattern
     * @param methodName The method name
     * @param mode       The mode name
     */
    public void set(final Application app, final String path, final String methodName, final Mode mode) {
        validateParameters(path, methodName);
        paths.add(path);

        Class<?> clazz = app.getClass();
        storeCommandLine(app, path);

        Method[] methods = getMethods(methodName, clazz);
        for (Method method : methods) {
            if (method != null) {
                initializePattern(app, path, method, mode);
            }
        }
    }

    /**
     * Register a method with a specific URL pattern and method name.
     *
     * @param app    The Application instance
     * @param path   The URL pattern
     * @param method The method name
     * @param mode   The mode name
     */
    public void set(final Application app, final String path, final Method method, final Mode mode) {
        org.tinystruct.system.annotation.Action actionAnnotation = method != null
                ? method.getAnnotation(org.tinystruct.system.annotation.Action.class)
                : null;
        this.set(app, path, method, mode, actionAnnotation != null && actionAnnotation.isAsync());
    }

    /**
     * Register a method with a specific URL pattern, method, mode, and async execution flag.
     *
     * @param app     The Application instance
     * @param path    The URL pattern
     * @param method  The method
     * @param mode    The mode name
     * @param isAsync Whether the action should be executed asynchronously off the server event loop
     */
    public void set(final Application app, final String path, final Method method, final Mode mode, final boolean isAsync) {
        validateParameters(path, method);
        paths.add(path);
        storeCommandLine(app, path);
        initializePattern(app, path, method, mode, isAsync);
    }

    /**
     * Register a new Action object.
     *
     * @param action The Action object to register
     */
    public void set(final Action action) {
        if (action == null || action.getPathRule() == null) {
            throw new IllegalArgumentException("Action or pathRule cannot be null.");
        }

        String group = extractGroupFromPattern(action.getPathRule());
        patternGroups.computeIfAbsent(group, k -> new CopyOnWriteArrayList<>()).add(action);
    }

    /** Shared empty argument array reused for parameterless route matches. */
    private static final Object[] EMPTY_ARGS = new Object[0];

    /**
     * Retrieve the Action object for a given URL pattern.
     * <p>
     * Uses index-based iteration over the copy-on-write group list, checks static literal and
     * integer-suffix fast paths before falling back to {@link Matcher}. The result is always a
     * copy of the registered {@link Action}, so callers may change it without affecting the route.
     *
     * @param path The URL pattern
     * @param mode The mode of action
     * @return The corresponding Action object or null if not found
     */
    public Action get(final String path, Mode mode) {
        Action bestMatch = null;
        Object[] bestArgs = EMPTY_ARGS;
        int bestPriority = Integer.MIN_VALUE; // assume lower numbers indicate higher priority
        String group = extractGroupFromPath(path);
        List<Action> actions = patternGroups.get(group);
        if (actions == null || actions.isEmpty()) {
            return null;
        }
        int size = actions.size();
        for (int idx = 0; idx < size; idx++) {
            Action action = actions.get(idx);
            Object[] matchedArgs = null;
            if (action.isStaticPath()) {
                if (action.matchesStaticPath(path)) {
                    matchedArgs = EMPTY_ARGS;
                }
            } else if (action.hasIntSuffixFastPath()) {
                String intArg = action.matchIntSuffix(path);
                if (intArg != null) {
                    matchedArgs = new Object[]{intArg};
                }
            } else {
                Matcher matcher = action.getPattern().matcher(path);
                if (matcher.matches()) {
                    int gc = matcher.groupCount();
                    if (gc == 0) {
                        matchedArgs = EMPTY_ARGS;
                    } else {
                        matchedArgs = new Object[gc];
                        for (int i = 0; i < gc; i++) {
                            matchedArgs[i] = matcher.group(i + 1);
                        }
                    }
                }
            }
            if (matchedArgs != null) {
                /*
                 * An explicit non-DEFAULT mode match (e.g. HTTP_GET vs DEFAULT) takes precedence
                 * immediately; for Mode.DEFAULT, continue scanning so higher-priority typed routes
                 * (e.g. int over String) win regardless of method registration order.
                 */
                if (mode != null && mode != Mode.DEFAULT && mode == action.getMode()) {
                    return new Action(action, matchedArgs);
                }

                if (action.getPriority() > bestPriority) {
                    bestMatch = action;
                    bestArgs = matchedArgs;
                    bestPriority = action.getPriority();
                }
            }
        }

        // Always hand out a copy: Action has public setters, and a caller changing the returned
        // object must never change the route that every other request shares.
        return bestMatch != null ? new Action(bestMatch, bestArgs) : null;
    }

    /**
     * Remove an Action object for a given URL pattern.
     *
     * @param action The URL pattern
     * @return True if the Action was removed, false otherwise
     */
    public boolean remove(final Action action) {
        String group = extractGroupFromPattern(action.getPathRule());
        List<Action> actions = patternGroups.get(group);
        if (actions != null && !actions.isEmpty())
            return actions.remove(action);
        return false;
    }

    /**
     * Get a collection of all registered Action objects.
     *
     * @return Collection of Action objects
     */
    public Collection<Action> list() {
        return patternGroups.values()
                .stream()
                .flatMap(List::stream)
                .collect(Collectors.toList());
    }

    /**
     * Return all paths has been registered.
     *
     * @return paths Set
     */
    public Collection<String> paths() {
        return Collections.unmodifiableSet(this.paths);
    }

    /**
     * Validate the specific path.
     *
     * @param path The path
     * @return String
     */
    public boolean validate(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }

        // Normalize the path by removing leading and trailing slashes
        // This reuse the normalization pattern found in extractGroupFromPath
        String normalizedPath = path.replaceAll("^/|/$", "");

        // Check if the path is explicitly registered or matches a dynamic action rule
        if (paths.contains(normalizedPath) || this.getAction(normalizedPath) != null) {
            return true;
        }

        return false;
    }

    /**
     * Get the CommandLine object for a given URL pattern.
     *
     * @param path The URL pattern
     * @return The corresponding CommandLine object or null if not found
     */
    public CommandLine getCommand(String path) {
        return getCommand(path, Mode.DEFAULT);
    }

    /**
     * Get the CommandLine object for a given URL pattern and Mode.
     * Falls back to DEFAULT mode if the requested mode is not available.
     *
     * @param path The URL pattern
     * @param mode The action mode
     * @return The corresponding CommandLine object or null if not found
     */
    public CommandLine getCommand(String path, Mode mode) {
        Map<Mode, CommandLine> map = commands.get(path);
        if (map == null || map.isEmpty()) return null;
        // Try exact mode
        if (mode != null && map.containsKey(mode)) return map.get(mode);
        // Fallback to DEFAULT
        if (map.containsKey(Mode.DEFAULT)) return map.get(Mode.DEFAULT);
        // Otherwise return any available command line (first entry)
        return map.values().stream().findFirst().orElse(null);
    }

    /**
     * Get the Action object for a given URL pattern and HTTP method type.
     *
     * @param path The URL pattern
     * @return The corresponding Action object or null if not found
     */
    public Action getAction(String path) {
        return this.getAction(path, Mode.DEFAULT);
    }

    /**
     * Get the Action object for a given URL pattern and HTTP method type.
     *
     * @param path The URL pattern
     * @param mode The mode of action
     * @return The corresponding Action object or null if not found
     */
    public Action getAction(String path, Mode mode) {
        Action action = this.get(path, mode);
        /*
         * Only retry with trailing-slash stripping when the path actually ends with '/',
         * avoiding StringUtilities allocation on normal unmatched paths.
         */
        if (action == null && path != null && !path.isEmpty() && path.charAt(path.length() - 1) == '/') {
            action = this.get(new StringUtilities(path).removeTrailingSlash(), mode);
        }

        return action;
    }

    /**
     * Validate required parameters are not null
     *
     * @param path         The URL pattern
     * @param methodObject The method object or name
     */
    private void validateParameters(String path, Object methodObject) {
        if (path == null || methodObject == null) {
            throw new IllegalArgumentException("Path or method cannot be null.");
        }
    }

    /**
     * Store CommandLine object if available
     *
     * @param app  The application instance
     * @param path The URL pattern
     */
    private void storeCommandLine(Application app, String path) {
        // Support nested map format: Map<String, Map<Mode, CommandLine>>
        for (Map.Entry<String, Map<Mode, CommandLine>> entry : app.getCommandLines().entrySet()) {
            String key = entry.getKey();
            Map<Mode, CommandLine> modeMap = entry.getValue();

            if (key.equals(path)) {
                // Put all available modes for this command name
                for (Map.Entry<Mode, CommandLine> me : modeMap.entrySet()) {
                    Mode m = me.getKey() == null ? Mode.DEFAULT : me.getKey();
                    commands.computeIfAbsent(path, k -> new ConcurrentHashMap<>()).put(m, me.getValue());
                }
            }
        }
    }

    /**
     * Initialize URL patterns based on the registered methods in the Application class.
     *
     * @param app    The Application instance
     * @param path   The URL pattern
     * @param method The method
     * @param mode   The execution mode
     */
    private void initializePattern(Application app, String path, Method method, Mode mode) {
        org.tinystruct.system.annotation.Action actionAnnotation = method != null
                ? method.getAnnotation(org.tinystruct.system.annotation.Action.class)
                : null;
        initializePattern(app, path, method, mode, actionAnnotation != null && actionAnnotation.isAsync());
    }

    /**
     * Initialize URL patterns based on the registered methods in the Application class.
     *
     * @param app     The Application instance
     * @param path    The URL pattern
     * @param method  The method
     * @param mode    The execution mode
     * @param isAsync Whether the action should be executed asynchronously
     */
    private void initializePattern(Application app, String path, Method method, Mode mode, boolean isAsync) {
        Class<?> clazz = app.getClass();
        String group = extractGroupFromPath(path);

        if (method != null) {
            PatternBuilder patternBuilder = buildPattern(path, method);
            Class<?>[] types = method.getParameterTypes();

            try {
                MethodHandles.Lookup lookup = MethodHandles.lookup();
                MethodHandle handle = lookup.findVirtual(clazz, method.getName(),
                        MethodType.methodType(method.getReturnType(), types));

                // compute() is atomic per group, so the id (the position in the group) and the
                // insertion happen together even when applications register concurrently.
                patternGroups.compute(group, (k, actions) -> {
                    List<Action> list = actions != null ? actions : new CopyOnWriteArrayList<>();
                    Action action = createAction(list.size(), app, patternBuilder.getExpression(),
                            handle, method.getName(), method.getReturnType(),
                            types, patternBuilder.getPriority(), mode);
                    action.setGenericParameterTypes(method.getGenericParameterTypes());
                    action.setAsync(isAsync);
                    list.add(action);
                    return list;
                });
            } catch (IllegalAccessException e) {
                throw new ApplicationRuntimeException(e);
            } catch (NoSuchMethodException e) {
                throw new ApplicationRuntimeException("Method not found", e);
            }
        }
    }

    /**
     * Create an Action object based on provided parameters
     */
    private Action createAction(int id, Application app, String expression, MethodHandle handle, String methodName,
            Class<?> returnType, Class<?>[] parameterTypes, int priority, Mode mode) {
        if (mode == Mode.DEFAULT) {
            return new Action(id, app, expression, handle, methodName, returnType, parameterTypes, priority);
        } else {
            return new Action(id, app, expression, handle, methodName, returnType, parameterTypes, priority, mode);
        }
    }

    /**
     * Build a pattern and calculate priority for method parameters
     */
    private PatternBuilder buildPattern(String path, Method method) {
        int priority = 0;
        Parameter[] parameters = method.getParameters();
        org.tinystruct.system.annotation.Action annotation = method
                .getAnnotation(org.tinystruct.system.annotation.Action.class);

        // Extract "data" parameters (skipping Request/Response)
        List<ParameterInfo> dataParams = new ArrayList<>();
        int dataIndex = 0;
        for (int i = 0; i < parameters.length; i++) {
            Parameter parameter = parameters[i];
            Class<?> type = parameter.getType();
            if (!Request.class.isAssignableFrom(type) && !Response.class.isAssignableFrom(type)) {
                String name = parameter.getName();
                // Check if there's an @Argument annotation providing a name
                if (annotation != null && i < annotation.arguments().length) {
                    name = annotation.arguments()[i].key();
                }
                dataParams.add(new ParameterInfo(dataIndex++, type, name));
            }
        }

        int parameterIndex = 0;
        String finalPath = path;

        if (path != null && !path.isEmpty()) {
            Matcher m = Pattern.compile("\\{([^/]*)\\}").matcher(path);
            StringBuilder sb = new StringBuilder();
            int lastEnd = 0;
            while (m.find()) {
                String placeholderName = m.group(1);
                ParameterInfo matchedParam = null;
                // Try to find a parameter by name
                for (ParameterInfo param : dataParams) {
                    if (param.name.equals(placeholderName)) {
                        matchedParam = param;
                        break;
                    }
                }

                // If not found by name, just take the next data parameter (fallback or
                // index-based)
                if (matchedParam == null && parameterIndex < dataParams.size()) {
                    matchedParam = dataParams.get(parameterIndex);
                }

                if (matchedParam != null) {
                    sb.append(path, lastEnd, m.start());
                    PatternPriority patternPriority = getPatternForType(matchedParam.type);
                    priority += patternPriority.getPriority();
                    sb.append("(").append(patternPriority.getPattern()).append(")");
                    parameterIndex++;
                    lastEnd = m.end();
                }
            }
            sb.append(path.substring(lastEnd));
            finalPath = sb.toString();
        }

        StringBuilder expression = new StringBuilder("^/?").append(finalPath);

        // Handle remaining parameters (Legacy behavior)
        StringBuilder patterns = new StringBuilder();
        while (parameterIndex < dataParams.size()) {
            ParameterInfo param = dataParams.get(parameterIndex++);
            PatternPriority patternPriority = getPatternForType(param.type);
            priority += patternPriority.getPriority();

            if (!patterns.isEmpty()) {
                patterns.append("/");
            }
            patterns.append("(").append(patternPriority.getPattern()).append(")");
        }

        if (!patterns.isEmpty()) {
            expression.append("/").append(patterns);
        }

        expression.append("$");
        return new PatternBuilder(expression.toString(), priority);
    }

    /**
     * Helper class to store pattern and priority together
     */
    private static class PatternPriority {
        private final String pattern;
        private final int priority;

        public PatternPriority(String pattern, int priority) {
            this.pattern = pattern;
            this.priority = priority;
        }

        public String getPattern() {
            return pattern;
        }

        public int getPriority() {
            return priority;
        }
    }

    /**
     * Helper class to build and store pattern expressions
     */
    private static class PatternBuilder {
        private final String expression;
        private final int priority;

        public PatternBuilder(String expression, int priority) {
            this.expression = expression;
            this.priority = priority;
        }

        public String getExpression() {
            return expression;
        }

        public int getPriority() {
            return priority;
        }
    }

    private static class ParameterInfo {
        final int index;
        final Class<?> type;
        final String name;

        ParameterInfo(int index, Class<?> type, String name) {
            this.index = index;
            this.type = type;
            this.name = name;
        }
    }

    /**
     * Gets pattern and priority for a specific parameter type
     */
    private PatternPriority getPatternForType(Class<?> type) {
        return TYPE_PATTERNS.getOrDefault(type, new PatternPriority("[^/]+", 0));
    }

    /**
     * Extracts the first static segment from a pattern.
     * Example: "^/?download/([^/]+)/([^/]+)$" -> "download"
     */
    private String extractGroupFromPattern(String pattern) {
        // Remove the start and end anchors (^ and $) and optional leading slash
        String cleanedPattern = pattern.replaceAll("^\\^/\\?|\\$$", "");
        // Split into segments
        String[] segments = cleanedPattern.split("/");
        // Return the first segment if it's static (not a regex group)
        if (segments.length > 0 && !segments[0].startsWith("(") && !segments[0].isEmpty()) {
            return segments[0];
        }
        // If no static segment is found, use a default group name
        return "other";
    }

    /**
     * Extracts the first path segment as the route-group lookup key without regex or array
     * allocations, stripping any leading or trailing slashes via index scanning.
     * Example: {@code "/download/123/abc"} -&gt; {@code "download"}, {@code "baseline11"} -&gt; {@code "baseline11"}.
     */
    private String extractGroupFromPath(String path) {
        if (path == null || path.isEmpty()) {
            return "other";
        }
        int len = path.length();
        int start = 0;
        while (start < len && path.charAt(start) == '/') {
            start++;
        }
        if (start == len) {
            return "other";
        }
        int end = len;
        while (end > start && path.charAt(end - 1) == '/') {
            end--;
        }
        int slash = path.indexOf('/', start);
        if (slash >= 0 && slash < end) {
            return path.substring(start, slash);
        }
        return (start == 0 && end == len) ? path : path.substring(start, end);
    }

    /**
     * Get methods and make it cacheable.
     *
     * @param methodName The method name
     * @param clazz      The class
     * @return Array of methods
     */
    private Method[] getMethods(String methodName, Class<?> clazz) {
        Cache instance = Cache.getInstance();

        String key = clazz.getName() + ":" + methodName;
        Method[] methods;
        if ((methods = (Method[]) instance.get(key)) == null) {
            methods = Arrays.stream(clazz.getMethods())
                    .filter(m -> m.getName().equals(methodName))
                    .toArray(Method[]::new);
            instance.set(key, methods);
        }
        return methods;
    }

    // Inner class to hold the singleton instance of ActionRegistry
    private static class SingletonHolder {
        private static final ActionRegistry INSTANCE = new ActionRegistry();
    }
}
