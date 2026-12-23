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
package org.tinystruct.application;

import org.tinystruct.Application;
import org.tinystruct.ApplicationException;
import org.tinystruct.ApplicationRuntimeException;
import org.tinystruct.http.Request;
import org.tinystruct.http.Response;
import org.tinystruct.system.annotation.Action.Mode;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import static org.tinystruct.http.Constants.HTTP_REQUEST;
import static org.tinystruct.http.Constants.HTTP_RESPONSE;

/**
 * Action represents a method mapped to a specific URL pattern in an application.
 */
public class Action implements org.tinystruct.application.Method<Object> {
    public static final int MAX_ARGUMENTS = 10;
    /** Shared empty argument array reused by zero-argument actions to avoid per-request allocations. */
    private static final Object[] EMPTY_ARGS = new Object[0];
    /*
     * Pre-classified parameter kind tags computed once at action registration time so request
     * dispatch can switch on a byte instead of performing repeated reflection/assignability checks.
     */
    private static final byte PARAM_OTHER = 0;
    private static final byte PARAM_REQUEST = 1;
    private static final byte PARAM_RESPONSE = 2;
    private static final byte PARAM_INT = 3;
    private static final byte PARAM_LONG = 4;
    private static final byte PARAM_STRING = 5;
    private static final byte PARAM_BOOLEAN = 6;
    private static final byte PARAM_DOUBLE = 7;
    private static final byte PARAM_FLOAT = 8;
    private static final byte PARAM_SHORT = 9;
    private static final byte PARAM_BYTE = 10;
    private static final byte PARAM_CHAR = 11;

    private static final Logger logger = Logger.getLogger(Action.class.getName());
    private final int id;
    private Pattern pattern;
    private final Application app;
    private final String method;
    private final MethodHandle methodHandle;
    /**
     * Pre-adapted MethodHandle with a fixed exact signature (0-3 Object args or Object[] spreader)
     * so invocation uses {@code invokeExact} instead of dynamic {@code invokeWithArguments}.
     */
    private final MethodHandle adaptedInvoker;
    private final Class<?>[] parameterTypes;
    /** Pre-classified parameter kinds parallel to {@link #parameterTypes}. */
    private final byte[] paramKinds;
    /** Cached check for whether {@link #returnType} is {@code void}. */
    private final boolean voidReturn;
    /** Non-null literal path (without leading slash) when {@link #pathRule} has no regex constructs. */
    private String staticPath;
    /** Non-null literal prefix ending with {@code '/'} when {@link #pathRule} is {@code ^/?prefix/(-?\d+)$}. */
    private String intSuffixPrefix;
    private Type[] genericParameterTypes;
    private final Class<?> returnType;
    private final int priority;
    private Mode mode;
    private boolean async;
    private String pathRule;
    private Object[] args = EMPTY_ARGS;

    /**
     * Constructs a new Action instance with the specified configuration parameters.
     *
     * <p>This constructor creates an Action that is fully defined by its unique identifier, associated
     * Application instance, URL pattern (expressed as a regular expression), method handle, method name,
     * return type, parameter types, and a priority level. The priority is used to determine the selection
     * order when multiple actions match a given URL.</p>
     *
     * @param id             A unique identifier for the action.
     * @param app            The Application instance associated with this action.
     * @param pathRule       The URL pattern (as a regular expression) that the action responds to.
     * @param methodHandle   A MethodHandle providing reflective access to the underlying method.
     * @param method         The name of the method to be executed when this action is invoked.
     * @param returnType     The return type of the underlying method.
     * @param parameterTypes An array of the parameter types expected by the method (excluding any Request/Response parameters).
     * @param priority       The priority of the action, determining its selection order when multiple actions match.
     */
    public Action(int id, Application app, String pathRule, MethodHandle methodHandle, String method, Class<?> returnType, Class<?>[] parameterTypes, int priority) {
        this.app = app;
        this.id = id;
        this.returnType = returnType;
        this.voidReturn = returnType != null && returnType.isAssignableFrom(Void.TYPE);
        this.method = method;
        this.methodHandle = methodHandle;
        this.parameterTypes = parameterTypes;
        this.paramKinds = classifyParams(parameterTypes);
        this.adaptedInvoker = adaptHandle(methodHandle, parameterTypes);
        this.applyPathRule(pathRule);
        this.priority = priority;
        this.mode = Mode.DEFAULT;
    }

    /**
     * Creates a new Action instance based on an existing Action, applying the resolved runtime arguments.
     *
     * <p>This copy constructor is typically used during request processing. It takes an existing Action
     * (which contains all the static configuration such as the URL pattern, method handle, etc.) and combines
     * it with the actual arguments (e.g., values extracted from the URL) to produce an instance that is ready
     * for invocation.</p>
     *
     * @param action The existing Action instance to copy.
     * @param args   An array of arguments extracted from the URL or request to be passed to the method.
     */
    public Action(Action action, Object[] args) {
        this.app = action.app;
        this.args = args;
        this.id = action.getId();
        this.returnType = action.getReturnType();
        this.voidReturn = action.voidReturn;
        this.method = action.getMethod();
        this.methodHandle = action.getMethodHandle();
        this.adaptedInvoker = action.adaptedInvoker;
        this.mode = action.getMode();
        this.async = action.isAsync();
        this.parameterTypes = action.getParameterTypes();
        this.paramKinds = action.paramKinds;
        this.genericParameterTypes = action.getGenericParameterTypes();
        this.pathRule = action.getPathRule();
        this.pattern = action.getPattern();
        this.staticPath = action.staticPath;
        this.intSuffixPrefix = action.intSuffixPrefix;
        this.priority = action.getPriority();
    }

    /**
     * Constructs a new Action instance with the specified configuration parameters, including a custom mode.
     *
     * <p>This constructor extends the basic Action configuration by allowing a specific execution {@code mode} to be set.
     * It leverages the primary constructor to initialize all common properties, and then overrides the default mode
     * with the provided value.</p>
     *
     * @param id             A unique identifier for the action.
     * @param app            The Application instance associated with this action.
     * @param pathRule       The URL pattern (expressed as a regular expression) that this action will respond to.
     * @param methodHandle   A MethodHandle that provides reflective access to the underlying method.
     * @param method         The name of the method to be executed when this action is invoked.
     * @param returnType     The return type of the underlying method.
     * @param parameterTypes An array representing the types of parameters expected by the method (excluding any Request/Response parameters).
     * @param priority       The priority of the action, used to determine the selection order when multiple actions match a given URL.
     * @param mode           The execution mode for the action, allowing for custom handling (e.g., distinguishing between GET, POST, etc.).
     */
    public Action(int id, Application app, String pathRule, MethodHandle methodHandle, String method, Class<?> returnType, Class<?>[] parameterTypes, int priority, Mode mode) {
        this(id, app, pathRule, methodHandle, method, returnType, parameterTypes, priority);
        this.mode = mode;
    }

    /**
     * Constructs a new Action instance with the specified configuration parameters, mode, and async flag.
     */
    public Action(int id, Application app, String pathRule, MethodHandle methodHandle, String method, Class<?> returnType, Class<?>[] parameterTypes, int priority, Mode mode, boolean async) {
        this(id, app, pathRule, methodHandle, method, returnType, parameterTypes, priority, mode);
        this.async = async;
    }

    /**
     * return the priority of the action.
     *
     * @return priority
     */
    public int getPriority() {
        return this.priority;
    }

    /**
     * Return the MethodHandle that provides reflective access to the underlying method.
     *
     * @return methodHandle
     */
    public MethodHandle getMethodHandle() {
        return this.methodHandle;
    }

    /**
     * Return the name of the method to be executed when this action is invoked.
     *
     * @return method
     */
    public String getMethod() {
        return this.method;
    }

    /**
     * Get the unique identifier for the action.
     *
     * @return The action's ID.
     */
    public int getId() {
        return this.id;
    }

    /**
     * Get the name of the associated application.
     *
     * @return The application name.
     */
    public String getApplicationName() {
        return this.app.getName();
    }

    /**
     * Set the context for the action.
     *
     * @param context The context to set.
     */
    public void setContext(Context context) {
        this.app.init(context);
    }

    /**
     * Returns the current thread-local {@link Context} bound to the underlying application, if any.
     */
    public Context getContext() {
        return this.app != null ? this.app.getContext() : null;
    }

    /**
     * Restores the application's thread-local {@link Context} to {@code previous} (removing it
     * when {@code previous} is {@code null}) so pooled worker threads do not retain stale
     * request/session/auth references after an action finishes or throws.
     */
    public void restoreContext(Context previous) {
        if (this.app == null) {
            return;
        }
        if (previous != null) {
            this.app.setContext(previous);
        } else if (this.app instanceof org.tinystruct.AbstractApplication) {
            this.app.destroy();
        } else {
            this.app.setContext(null);
        }
    }

    /**
     * Get the URL pattern associated with the action.
     *
     * @return The URL pattern.
     */
    public String getPathRule() {
        return pathRule;
    }

    /**
     * Set the URL pattern associated with the action.
     *
     * @param path The URL pattern to set.
     */
    public void setPathRule(String path) {
        this.applyPathRule(path);
    }

    /**
     * Stores the path rule and recomputes everything derived from it (the compiled pattern and the
     * static and integer-suffix fast paths), so they never disagree with the rule.
     */
    private void applyPathRule(String path) {
        this.pathRule = path;
        this.pattern = Pattern.compile(path);
        this.staticPath = extractStaticPath(path);
        this.intSuffixPrefix = this.staticPath == null ? extractIntSuffixPrefix(path) : null;
    }

    /**
     * Execute the action with the provided arguments.
     *
     * @param args The arguments to use during execution.
     * @return The result of the execution.
     * @throws ApplicationException If there is an error during execution.
     */
    @Override
    public Object execute(Object[] args) throws ApplicationException {
        if (methodHandle != null) {
            Application app;
            Context context;
            if ((context = this.app.getContext()) == null || (app = this.app.getInstance(context)) == null) {
                app = this.app;
            }

            /*
             * Resolve and convert action arguments inside a dedicated try/catch so only argument
             * conversion failures map to HTTP 400. Method invocation runs outside this block so an
             * ApplicationRuntimeException thrown by action code (e.g. DB failure, missing template)
             * propagates as a 500 carrying the method name and message.
             */
            int paramCount = this.parameterTypes.length;
            Object[] callArgs;
            try {
                if (adaptedInvoker != null) {
                    callArgs = paramCount == 0 ? EMPTY_ARGS : resolveAllParams(args, context);
                } else {
                    callArgs = paramCount > 0 ? getArguments(app, args, this.parameterTypes, context) : new Object[]{app};
                }
            } catch (ApplicationRuntimeException e) {
                // Malformed client input (e.g. an out-of-range number): a 400 with a generic
                // message. The parser's own message stays in the log, not in the response.
                logger.fine("Argument conversion failed for " + method + ": " + e.getMessage());
                ApplicationException badRequest = new ApplicationException("Bad request: invalid argument.", 400);
                badRequest.initCause(e);
                throw badRequest;
            }

            try {
                /*
                 * Dispatch through the pre-adapted exact MethodHandle: 0-3 parameters are passed
                 * individually, 4+ through the pre-built Object[] spreader. This avoids the
                 * MethodHandle.invokeWithArguments overhead on every call.
                 */
                Object result;
                if (adaptedInvoker != null) {
                    switch (paramCount) {
                        case 0:
                            result = adaptedInvoker.invokeExact(app);
                            break;
                        case 1:
                            result = adaptedInvoker.invokeExact(app, callArgs[0]);
                            break;
                        case 2:
                            result = adaptedInvoker.invokeExact(app, callArgs[0], callArgs[1]);
                            break;
                        case 3:
                            result = adaptedInvoker.invokeExact(app, callArgs[0], callArgs[1], callArgs[2]);
                            break;
                        default:
                            result = adaptedInvoker.invokeExact(app, callArgs);
                            break;
                    }
                } else {
                    result = methodHandle.invokeWithArguments(callArgs);
                }

                // Handle void return type specifically.
                if (this.voidReturn) {
                    app.destroy(); // Trigger destruction logic if applicable.
                    if (!app.isTemplateRequired()) return null;
                    return app.toString();
                }

                return result;
            } catch (InvocationTargetException e) {
                // Handle target-specific exceptions.
                throw new ApplicationException(method + ": " + e.getTargetException().getMessage(), e.getTargetException());
            } catch (ApplicationException e) {
                // Keep the status the action chose (e.g. 404), which wrapping used to drop.
                ApplicationException wrapped = new ApplicationException(method + ": " + e.getMessage(), e.getStatus());
                wrapped.initCause(e);
                throw wrapped;
            } catch (Throwable e) {
                // General error handling.
                throw new ApplicationException(method + ": " + e.getMessage(), e);
            }
        }

        logger.warning("Unsupported Operation.");
        throw new UnsupportedOperationException();
    }

    /**
     * Resolves and converts a single action parameter at {@code paramIndex}, pulling
     * {@link Request}/{@link Response} from the active {@link Context} or converting the
     * corresponding URL path argument according to its pre-classified {@link #paramKinds} tag.
     *
     * @param paramIndex index in {@link #parameterTypes}
     * @param dataIndex  index in the extracted path {@code args} array
     * @param args       extracted path arguments
     * @param context    current request context
     * @return the resolved argument value ready for {@code invokeExact}
     */
    private Object resolveParam(int paramIndex, int dataIndex, Object[] args, Context context) {
        byte kind = paramKinds[paramIndex];
        if (kind == PARAM_REQUEST) {
            return context != null ? context.getAttribute(HTTP_REQUEST) : null;
        }
        if (kind == PARAM_RESPONSE) {
            return context != null ? context.getAttribute(HTTP_RESPONSE) : null;
        }
        Object arg = (args != null && dataIndex < args.length) ? args[dataIndex] : null;
        if (arg == null) {
            return null;
        }
        try {
            switch (kind) {
                case PARAM_STRING:
                    return arg instanceof String ? arg : String.valueOf(arg);
                case PARAM_INT:
                    return arg instanceof Integer ? arg : Integer.parseInt(String.valueOf(arg));
                case PARAM_LONG:
                    return arg instanceof Long ? arg : Long.parseLong(String.valueOf(arg));
                case PARAM_BOOLEAN:
                    return arg instanceof Boolean ? arg : Boolean.parseBoolean(String.valueOf(arg));
                case PARAM_DOUBLE:
                    return arg instanceof Double ? arg : Double.parseDouble(String.valueOf(arg));
                case PARAM_FLOAT:
                    return arg instanceof Float ? arg : Float.parseFloat(String.valueOf(arg));
                case PARAM_SHORT:
                    return arg instanceof Short ? arg : Short.parseShort(String.valueOf(arg));
                case PARAM_BYTE:
                    return arg instanceof Byte ? arg : Byte.parseByte(String.valueOf(arg));
                case PARAM_CHAR: {
                    String s = String.valueOf(arg);
                    return s.isEmpty() ? '\u0000' : s.charAt(0);
                }
                default: {
                    Class<?> targetType = this.parameterTypes[paramIndex];
                    Type genericType = genericParameterTypes != null
                            && genericParameterTypes.length == this.parameterTypes.length
                            ? genericParameterTypes[paramIndex] : targetType;
                    return convertArgument(arg, targetType, genericType);
                }
            }
        } catch (ApplicationRuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new ApplicationRuntimeException("Error converting argument: " + arg, e);
        }
    }

    /**
     * Resolves all parameters into an {@code Object[]} for actions with 4 or more parameters
     * invoked through the pre-built spreader handle.
     *
     * @param args    extracted path arguments
     * @param context current request context
     * @return array of resolved parameter values
     */
    private Object[] resolveAllParams(Object[] args, Context context) {
        int n = this.parameterTypes.length;
        Object[] out = new Object[n];
        int dataIdx = 0;
        for (int i = 0; i < n; i++) {
            out[i] = resolveParam(i, dataIdx, args, context);
            if (paramKinds[i] != PARAM_REQUEST && paramKinds[i] != PARAM_RESPONSE) {
                dataIdx++;
            }
        }
        return out;
    }

    /**
     * Pre-classifies each parameter type once at registration time into a compact {@code byte} tag
     * so hot-path argument binding avoids repeated reflection and string comparisons.
     *
     * @param types method parameter types
     * @return parallel array of {@code PARAM_*} tags
     */
    private static byte[] classifyParams(Class<?>[] types) {
        if (types == null || types.length == 0) {
            return new byte[0];
        }
        byte[] kinds = new byte[types.length];
        for (int i = 0; i < types.length; i++) {
            Class<?> t = types[i];
            if (t.isAssignableFrom(Request.class)) {
                kinds[i] = PARAM_REQUEST;
            } else if (t.isAssignableFrom(Response.class)) {
                kinds[i] = PARAM_RESPONSE;
            } else if (t == String.class) {
                kinds[i] = PARAM_STRING;
            } else if (t == int.class || t == Integer.class) {
                kinds[i] = PARAM_INT;
            } else if (t == long.class || t == Long.class) {
                kinds[i] = PARAM_LONG;
            } else if (t == boolean.class || t == Boolean.class) {
                kinds[i] = PARAM_BOOLEAN;
            } else if (t == double.class || t == Double.class) {
                kinds[i] = PARAM_DOUBLE;
            } else if (t == float.class || t == Float.class) {
                kinds[i] = PARAM_FLOAT;
            } else if (t == short.class || t == Short.class) {
                kinds[i] = PARAM_SHORT;
            } else if (t == byte.class || t == Byte.class) {
                kinds[i] = PARAM_BYTE;
            } else if (t == char.class || t == Character.class) {
                kinds[i] = PARAM_CHAR;
            } else {
                kinds[i] = PARAM_OTHER;
            }
        }
        return kinds;
    }

    /**
     * Pre-adapts a virtual {@link MethodHandle} to a fixed exact {@link MethodType} taking
     * {@link Application} plus 0-3 {@code Object} parameters (or a single {@code Object[]}
     * spreader for 4+ parameters), enabling JIT-inlinable {@code invokeExact} calls.
     *
     * @param handle the raw virtual method handle
     * @param types  the target method's parameter types
     * @return an adapted invoker handle, or {@code null} if adaptation is not supported
     */
    private static MethodHandle adaptHandle(MethodHandle handle, Class<?>[] types) {
        if (handle == null) {
            return null;
        }
        int n = types != null ? types.length : 0;
        try {
            if (n == 0) {
                return handle.asType(MethodType.methodType(Object.class, Application.class));
            } else if (n == 1) {
                return handle.asType(MethodType.methodType(Object.class, Application.class, Object.class));
            } else if (n == 2) {
                return handle.asType(MethodType.methodType(Object.class, Application.class, Object.class, Object.class));
            } else if (n == 3) {
                return handle.asType(MethodType.methodType(Object.class, Application.class, Object.class, Object.class, Object.class));
            } else {
                return handle.asSpreader(Object[].class, n)
                        .asType(MethodType.methodType(Object.class, Application.class, Object[].class));
            }
        } catch (Throwable t) {
            logger.fine("Cannot adapt " + handle + " for invokeExact, using invokeWithArguments: " + t);
            return null;
        }
    }

    /**
     * Extracts the literal path (without leading slash) if {@code rule} has the exact shape
     * {@code ^/?<literal>$} with no regex metacharacters, allowing {@link ActionRegistry} to
     * match static routes without allocating a {@link java.util.regex.Matcher}.
     *
     * @param rule the compiled regex path rule
     * @return the static literal path, or {@code null} if the rule uses regex syntax
     */
    private static String extractStaticPath(String rule) {
        if (rule == null || !rule.startsWith("^/?") || !rule.endsWith("$")) {
            return null;
        }
        String inner = rule.substring(3, rule.length() - 1);
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            switch (c) {
                case '(': case ')': case '[': case ']': case '{': case '}':
                case '\\': case '.': case '*': case '+': case '?': case '^': case '$': case '|':
                    return null;
                default:
                    break;
            }
        }
        return inner;
    }

    /**
     * Extracts a literal prefix ending with {@code '/'} if {@code rule} has the exact shape
     * {@code ^/?<literal>/(-?\d+)$} (such as {@code delay/{ms}} or {@code json/{count}}),
     * enabling fast prefix + integer validation without regex matching.
     *
     * @param rule the compiled regex path rule
     * @return the static prefix including trailing {@code '/'}, or {@code null} otherwise
     */
    private static String extractIntSuffixPrefix(String rule) {
        final String suffix = "/(-?\\d+)$";
        if (rule == null || !rule.startsWith("^/?") || !rule.endsWith(suffix)) {
            return null;
        }
        String inner = rule.substring(3, rule.length() - suffix.length());
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            switch (c) {
                case '(': case ')': case '[': case ']': case '{': case '}':
                case '\\': case '.': case '*': case '+': case '?': case '^': case '$': case '|':
                    return null;
                default:
                    break;
            }
        }
        return inner + "/";
    }

    /**
     * Returns whether this action matches a purely static literal path.
     *
     * @return {@code true} if static fast-path matching is available
     */
    boolean isStaticPath() {
        return this.staticPath != null;
    }

    /**
     * Matches {@code path} against {@link #staticPath}, tolerating a single optional leading
     * {@code '/'} with zero allocations.
     *
     * @param path request path
     * @return {@code true} if the path matches exactly
     */
    boolean matchesStaticPath(String path) {
        if (this.staticPath == null || path == null) {
            return false;
        }
        int sLen = this.staticPath.length();
        int pLen = path.length();
        if (pLen == sLen) {
            return path.equals(this.staticPath);
        }
        if (pLen == sLen + 1 && path.charAt(0) == '/') {
            return path.regionMatches(1, this.staticPath, 0, sLen);
        }
        return false;
    }

    /**
     * Returns whether this action supports the single-integer-suffix fast path.
     *
     * @return {@code true} if {@link #matchIntSuffix(String)} can be used instead of regex
     */
    boolean hasIntSuffixFastPath() {
        return this.intSuffixPrefix != null;
    }

    /**
     * Matches {@code path} against {@link #intSuffixPrefix} followed by a signed base-10 integer
     * segment, returning the integer substring on match or {@code null} otherwise.
     *
     * @param path request path
     * @return the extracted integer string, or {@code null} if {@code path} does not match
     */
    String matchIntSuffix(String path) {
        String prefix = this.intSuffixPrefix;
        if (prefix == null || path == null) {
            return null;
        }
        int offset = (!path.isEmpty() && path.charAt(0) == '/') ? 1 : 0;
        int prefLen = prefix.length();
        if (path.length() <= offset + prefLen || !path.regionMatches(offset, prefix, 0, prefLen)) {
            return null;
        }
        int numStart = offset + prefLen;
        int len = path.length();
        int i = numStart;
        if (path.charAt(i) == '-') {
            i++;
            if (i == len) return null;
        }
        for (; i < len; i++) {
            char c = path.charAt(i);
            if (c < '0' || c > '9') {
                return null;
            }
        }
        return path.substring(numStart);
    }

    private Class<?> getReturnType() {
        return this.returnType;
    }

    private Class<?>[] getParameterTypes() {
        return this.parameterTypes;
    }

    public Type[] getGenericParameterTypes() {
        return genericParameterTypes;
    }

    /**
     * Sets the generic parameter types of the underlying method (one per entry of the parameter
     * types, including any {@code Request}/{@code Response}). They let string arguments be
     * converted to collections of enums, such as {@code Set<Role>}.
     *
     * @param genericParameterTypes the method's generic parameter types
     */
    public void setGenericParameterTypes(Type[] genericParameterTypes) {
        this.genericParameterTypes = genericParameterTypes;
    }

    /**
     * Execute the action without providing specific arguments.
     *
     * @return The result of the execution.
     * @throws ApplicationException If there is an error during execution.
     */
    public Object execute() throws ApplicationException {
        if (app == null) {
            throw new ApplicationException("Undefined Application.");
        }

        Context ctx = app.getContext();
        if (ctx != null && ctx.getAttribute("--help") != null) {
            return app.help();
        }

        return this.execute(this.args);
    }

    /**
     * Converts an array of arguments to match the specified target types, using a context for special cases.
     *
     * @param args    The input arguments to convert.
     * @param types   The target types for each argument.
     * @param context The context providing additional information for certain types like Request or Response.
     * @return An array of converted arguments matching the target types.
     */
    private Object[] getArguments(Application instance, Object[] args, Class<?>[] types, Context context) {
        // Initialize the resulting arguments array start with the instance.
        Object[] arguments = new Object[types.length + 1];
        arguments[0] = instance;

        // If no target types are specified, return the arguments as-is, which only includes the instance.
        if (types.length == 0) return arguments;
        int i = 0;
        // Iterate over each target type.
        for (int n = 0; n < types.length; n++) {
            Class<?> targetType = types[n];
            if (!targetType.isAssignableFrom(Request.class) && !targetType.isAssignableFrom(Response.class)) {
                Object arg = (args != null && i < args.length) ? args[i++] : null;

                // Convert the argument to the required target type, if provided.
                if (arg != null) {
                    Type genericType = genericParameterTypes != null
                            && genericParameterTypes.length == types.length ? genericParameterTypes[n] : targetType;
                    arguments[n + 1] = convertArgument(arg, targetType, genericType);
                }
            } else {
                // Handle context-specific arguments like Request and Response.
                if (context != null) {
                    if (targetType.isAssignableFrom(Request.class) && context.getAttribute(HTTP_REQUEST) != null) {
                        arguments[n + 1] = context.getAttribute(HTTP_REQUEST);
                    } else if (targetType.isAssignableFrom(Response.class) && context.getAttribute(HTTP_RESPONSE) != null) {
                        arguments[n + 1] = context.getAttribute(HTTP_RESPONSE);
                    }
                }
            }
        }

        return arguments;
    }

    /**
     * Converts a single argument to the specified target type.
     *
     * @param arg        The argument to convert.
     * @param targetType The target type to convert to.
     * @return The converted argument.
     */
    @SuppressWarnings("unchecked")
    private Object convertArgument(Object arg, Class<?> targetType, Type genericType) {
        if (arg == null) {
            return null; // Return null if the input argument is null.
        }

        // A comma-separated string becomes a Set or List of enum constants, e.g. "ADMIN,USER" for Set<Role>.
        if (arg instanceof CharSequence && Collection.class.isAssignableFrom(targetType)) {
            Class<?> element = enumElementType(genericType);
            if (element != null && (targetType.isAssignableFrom(LinkedHashSet.class)
                    || targetType.isAssignableFrom(ArrayList.class))) {
                try {
                    List<Object> constants = new ArrayList<>();
                    for (String name : arg.toString().split(",")) {
                        if (!name.isBlank()) constants.add(Enum.valueOf((Class<Enum>) element, name.trim()));
                    }
                    if (targetType.isAssignableFrom(LinkedHashSet.class)) {
                        return new LinkedHashSet<>(constants);
                    }
                    return constants;
                } catch (Exception e) {
                    throw new ApplicationRuntimeException("Error converting argument: " + arg, e);
                }
            }
        }

        String _arg = String.valueOf(arg); // Convert argument to string for parsing.
        try {
            // Handle Date type conversion.
            if (Date.class.isAssignableFrom(targetType)) {
                return parseDate(_arg);
            }
            // Handle primitive and wrapper number types.
            else if (targetType.isPrimitive() || Number.class.isAssignableFrom(targetType)) {
                return parsePrimitive(_arg, targetType);
            }
            // Handle Boolean type conversion.
            else if (Boolean.TYPE.isAssignableFrom(targetType) || Boolean.class.isAssignableFrom(targetType)) {
                return Boolean.valueOf(_arg);
            } else if (targetType.isEnum()) {
                return Enum.valueOf((Class<Enum>) targetType, _arg);
            }
            // Default case: Return the argument as-is.
            else {
                return arg;
            }
        } catch (Exception e) {
            // Wrap and rethrow any conversion errors with additional context.
            throw new ApplicationRuntimeException("Error converting argument: " + _arg, e);
        }
    }

    /** The enum class of a {@code Collection<E>} type, or {@code null} if it is not a collection of enums. */
    private static Class<?> enumElementType(Type type) {
        if (type instanceof ParameterizedType) {
            Type[] args = ((ParameterizedType) type).getActualTypeArguments();
            if (args.length == 1 && args[0] instanceof Class && ((Class<?>) args[0]).isEnum()) {
                return (Class<?>) args[0];
            }
        }
        return null;
    }

    /**
     * Parses a date string into a Date object, using appropriate date formats.
     *
     * @param dateString The date string to parse.
     * @return The parsed Date object.
     * @throws ParseException If the date string cannot be parsed.
     */
    private Date parseDate(String dateString) throws ParseException {
        String defaultDateFormat = "yyyy-MM-dd HH:mm:ss";
        String extendedDateFormat = "yyyy-MM-dd HH:mm:ss z";

        // Choose the appropriate format based on the input length.
        SimpleDateFormat formatter = dateString.length() < extendedDateFormat.length()
                ? new SimpleDateFormat(defaultDateFormat)
                : new SimpleDateFormat(extendedDateFormat);

        return formatter.parse(dateString);
    }

    /**
     * Parses a string into a primitive or wrapper type object.
     *
     * @param arg        The string representation of the argument.
     * @param targetType The target type to convert to.
     * @return The converted primitive or wrapper type object.
     */
    private Object parsePrimitive(String arg, Class<?> targetType) {
        // Switch block for both null handling and type conversion
        switch (targetType.getName()) {
            case "int":
            case "java.lang.Integer":
                return (arg == null) ? 0 : Integer.parseInt(arg);
            case "long":
            case "java.lang.Long":
                return (arg == null) ? 0L : Long.parseLong(arg);
            case "float":
            case "java.lang.Float":
                return (arg == null) ? 0.0f : Float.parseFloat(arg);
            case "double":
            case "java.lang.Double":
                return (arg == null) ? 0.0d : Double.parseDouble(arg);
            case "boolean":
            case "java.lang.Boolean":
                return Boolean.parseBoolean(arg);
            case "char":
            case "java.lang.Character":
                return (arg == null || arg.isEmpty()) ? '\u0000' : arg.charAt(0);
            case "short":
            case "java.lang.Short":
                return (arg == null) ? (short) 0 : Short.parseShort(arg);
            case "byte":
            case "java.lang.Byte":
                return (arg == null) ? (byte) 0 : Byte.parseByte(arg);
            default:
                throw new IllegalArgumentException("Unsupported type: " + targetType.getName());
        }
    }


    /**
     * Set the arguments for the action.
     *
     * @param args The arguments to set.
     */
    public void setArguments(final Object[] args) {
        this.args = args.clone();
    }

    /**
     * Get the pattern associated with the action.
     *
     * @return The pattern.
     */
    public Pattern getPattern() {
        return pattern;
    }

    public Mode getMode() {
        return mode;
    }

    public boolean isAsync() {
        return async;
    }

    public void setAsync(boolean async) {
        this.async = async;
    }

}

