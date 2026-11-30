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
package org.tinystruct.mcp;

import org.tinystruct.ApplicationException;
import org.tinystruct.data.component.Builder;
import org.tinystruct.system.annotation.Action;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/**
 * Implementation of MCPResource for tools.
 * Represents an executable function in the MCP protocol.
 * <p>
 * Tools are resources that perform operations when executed. They take parameters
 * according to their schema and return results. Tools can be executed locally or
 * remotely through an MCP client.
 * </p>
 */
public class MCPTool extends AbstractMCPResource {
    private static final Logger LOGGER = Logger.getLogger(MCPTool.class.getName());
    private Builder schema;
    private final boolean supportsLocalExecution;

    /**
     * Constructs a new MCPTool for local execution with no schema.
     *
     * @param name The name of the tool (must not be null or empty)
     * @param description The description of the tool
     */
    public MCPTool(String name, String description) {
        this(name, description, null, null, true);
    }

    /**
     * Constructs a new MCPTool for local execution with a schema.
     *
     * @param name The name of the tool (must not be null or empty)
     * @param description The description of the tool
     * @param schema The schema for the tool parameters
     */
    public MCPTool(String name, String description, Builder schema) {
        this(name, description, schema, null, true);
    }

    /**
     * Constructs a new MCPTool for remote or local execution, without schema.
     *
     * @param name The name of the tool (must not be null or empty)
     * @param description The description of the tool
     * @param client The MCP client to use for execution (maybe null for local tools)
     */
    public MCPTool(String name, String description, MCPClient client) {
        this(name, description, null, client, client == null);
    }

    /**
     * Constructs a new MCPTool for remote or local execution, with schema and explicit local execution flag.
     *
     * @param name The name of the tool (must not be null or empty)
     * @param description The description of the tool
     * @param schema The schema for the tool parameters (maybe null)
     * @param client The MCP client to use for execution (maybe null for local tools)
     */
    public MCPTool(String name, String description, Builder schema, MCPClient client) {
        this(name, description, schema, client, client == null);
    }

    /**
     * Constructs a new MCPTool for remote or local execution, with schema and explicit local execution flag.
     *
     * @param name The name of the tool (must not be null or empty)
     * @param description The description of the tool
     * @param schema The schema for the tool parameters (maybe null)
     * @param client The MCP client to use for execution (maybe null for local tools)
     * @param supportsLocalExecution Whether this tool supports local execution
     */
    public MCPTool(String name, String description, Builder schema, MCPClient client, boolean supportsLocalExecution) {
        super(name, description, client);
        this.schema = schema;
        this.supportsLocalExecution = supportsLocalExecution;
    }

    /**
     * Returns the type of this resource.
     * <p>
     * This method indicates that this resource is a tool.
     * </p>
     *
     * @return The resource type, which is always {@link ResourceType#TOOL}
     */
    @Override
    public ResourceType getType() {
        return ResourceType.TOOL;
    }

    /**
     * Get the JSON schema of the tool parameters.
     * <p>
     * The schema describes the parameters that the tool accepts, including their
     * types, constraints, and descriptions.
     * </p>
     *
     * @return The schema as a Builder object (maybe null)
     */
    public Builder getSchema() {
        return schema;
    }

    /**
     * Set the JSON schema of the tool parameters.
     * <p>
     * This method allows updating the schema after the tool has been created.
     * </p>
     *
     * @param schema The new schema to set (must not be null)
     * @throws IllegalArgumentException If the schema is null
     */
    public void setSchema(Builder schema) {
        if (schema == null) {
            throw new IllegalArgumentException("Schema cannot be null");
        }
        this.schema = schema;
    }

    /**
     * Validates the parameters against the schema.
     * <p>
     * This method checks that:
     * <ul>
     *   <li>All required parameters are present</li>
     *   <li>Parameter types match the schema</li>
     *   <li>Enum values are valid</li>
     * </ul>
     * </p>
     *
     * @param builder The parameters to validate
     * @throws MCPException If the parameters are invalid
     */
    @Override
    protected void validateParameters(Builder builder) throws MCPException {
        validateParameters(builder, schema, name);
    }

    /**
     * Validates parameters against a given schema.
     *
     * @param builder The parameters to validate
     * @param schema The schema to validate against
     * @param toolName The name of the tool
     * @throws MCPException If the parameters are invalid
     */
    public static void validateParameters(Builder builder, Builder schema, String toolName) throws MCPException {
        if (schema == null) {
            // No schema to validate against
            return;
        }

        List<String> validationErrors = new ArrayList<>();

        // Check required parameters
        for (String param : SchemaGenerator.stringList(schema.get("required"))) {
            if (!builder.containsKey(param) || builder.get(param) == null) {
                validationErrors.add("Missing required parameter: " + param);
            }
        }

        // Check parameter types and constraints
        if (schema.get("properties") instanceof Builder properties && !builder.isEmpty()) {

            for (String paramName : builder.keySet()) {
                if (properties.get(paramName) instanceof Builder paramSchema) {
                    Object paramValue = builder.get(paramName);

                    // Skip null values (already checked in required validation)
                    if (paramValue == null) {
                        continue;
                    }

                    // Type validation
                    if (paramSchema.containsKey("type")) {
                        String expectedType = paramSchema.get("type").toString();
                        if (!validateType(paramValue, expectedType)) {
                            validationErrors.add("Parameter '" + paramName + "' has invalid type. Expected: " +
                                                expectedType + ", Got: " + paramValue.getClass().getSimpleName());
                        }
                    }

                    // Enum validation
                    List<String> enumValues = SchemaGenerator.stringList(paramSchema.get("enum"));
                    if (!enumValues.isEmpty() && !enumValues.contains(paramValue.toString())) {
                        validationErrors.add("Parameter '" + paramName + "' has invalid value. Expected one of: " +
                                            String.join(", ", enumValues) + ", Got: " + paramValue);
                    }
                } else if (properties.containsKey(paramName)) {
                    // Declared without a usable schema: accept the value as is.
                    continue;
                } else {
                    validationErrors.add("Unknown parameter: " + paramName);
                }
            }
        }

        // If there are validation errors, throw an exception
        if (!validationErrors.isEmpty()) {
            throw new MCPException("Parameter validation failed for tool '" + toolName + "': " +
                                  String.join("; ", validationErrors));
        }
    }

    /**
     * Validates that a parameter value matches the expected type.
     *
     * @param value The parameter value
     * @param expectedType The expected type from the schema
     * @return true if the value matches the expected type, false otherwise
     */
    private static boolean validateType(Object value, String expectedType) {
        switch (expectedType) {
            case "string":
                return value instanceof String;
            case "number":
                return value instanceof Number;
            case "integer":
                if (value instanceof Number) {
                    double d = ((Number) value).doubleValue();
                    return d == Math.floor(d);
                }
                return value instanceof Integer || value instanceof Long;
            case "boolean":
                return value instanceof Boolean;
            case "array":
                return value instanceof List || value instanceof Object[] || value.getClass().isArray() || value instanceof org.tinystruct.data.component.Builders;
            case "object":
                return value instanceof Builder;
            default:
                LOGGER.warning("Unknown type in schema: " + expectedType);
                return true; // Unknown type, assume valid
        }
    }

    /**
     * Checks if the tool supports local execution.
     *
     * @return true if the tool supports local execution, false otherwise
     */
    @Override
    protected boolean supportsLocalExecution() {
        return supportsLocalExecution;
    }

    /**
     * Executes the tool in this process. Subclasses that support local execution override this.
     * <p>
     * The default implementation delegates to the MCP client when the tool has one, so a tool
     * marked for local execution without a local implementation still works remotely.
     * </p>
     *
     * @param builder The parameters to use for execution
     * @return The result of the execution
     * @throws MCPException If the tool has no local implementation and no client
     */
    @Override
    protected Object executeLocally(Builder builder) throws MCPException {
        if (client != null) {
            try {
                return client.callTool(name, builder);
            } catch (java.io.IOException e) {
                throw new MCPException("Error executing tool remotely: " + name + " - " + e.getMessage(), e);
            }
        }
        throw new MCPException("Local execution not implemented for tool: " + name
                + ", and it has no MCP client to run it remotely");
    }

    /**
     * Executes the tool.
     * <p>
     * A tool that supports local execution runs {@link #executeLocally(Builder)}; otherwise the
     * call goes to the MCP client. Local execution is chosen explicitly by the tool's author,
     * so it takes precedence even when the tool also has a client.
     * </p>
     */
    @Override
    public Object execute(Builder builder) throws MCPException {
        try {
            // Validate parameters
            validateParameters(builder);

            // Execute the tool
            if (supportsLocalExecution()) {
                // Local execution
                return executeLocally(builder);
            } else if (client != null) {
                // Remote execution through MCP client
                return client.callTool(name, builder);
            } else {
                throw new MCPException("Local execution not implemented for tool: " + name
                        + ", and it has no MCP client to run it remotely");
            }
        } catch (MCPException e) {
            throw e; // Re-throw MCPException as is
        } catch (Exception e) {
            throw new MCPException("Error executing tool: " + name + " - " + e.getMessage(), e);
        }
    }

    /**
     * Inner static class representing an individual tool method for MCP.
     */
    public static class ToolMethod {
        private static final Logger LOGGER = Logger.getLogger(ToolMethod.class.getName());
        
        private final String name;
        private final String description;
        private final Builder schema;
        private final Method method;
        private final Object toolInstance;
        private final List<ParameterInfo> parameters;
        /** Java parameter index for each {@code @Argument}, in declaration order. */
        private final int[] binding;

        /**
         * Information about a tool method parameter.
         */
        public static class ParameterInfo {
            private final String name;
            private final String type;
            private final String description;
            private final boolean required;
            private final String[] enumValues;

            public ParameterInfo(String name, String type, String description, boolean required, String[] enumValues) {
                this.name = name;
                this.type = type;
                this.description = description;
                this.required = required;
                this.enumValues = enumValues;
            }

            public String getName() { return name; }
            public String getType() { return type; }
            public String getDescription() { return description; }
            public boolean isRequired() { return required; }
            public String[] getEnumValues() { return enumValues; }
        }

        /**
         * Constructs a new MCPToolMethod from a method and its Action annotation.
         *
         * @param method The Java method
         * @param action The Action annotation
         * @param toolInstance The tool instance that contains this method
         */
        public ToolMethod(Method method, Action action, Object toolInstance) {
            this.method = method;
            this.toolInstance = toolInstance;
            this.name = action.value();
            this.description = action.description();
            this.parameters = SchemaGenerator.extractParameters(action);
            
            // Generate schema from parameters
            this.schema = SchemaGenerator.generateSchema(this.parameters);
            this.binding = bindingOrder();
            if (this.parameters.size() != method.getParameterCount()) {
                LOGGER.warning("Tool method " + name + " declares " + this.parameters.size()
                        + " @Argument(s) but " + method.getName() + " takes " + method.getParameterCount()
                        + " parameter(s); arguments are bound in declaration order");
            }
        }

        public String getName() { return name; }
        public String getDescription() { return description; }
        public Builder getSchema() { return schema; }
        public List<ParameterInfo> getParameters() { return parameters; }

        public Object execute(Builder parameters) throws MCPException {
            return invoke(bind(parameters));
        }

        /**
         * Validates the parameters against this method's schema and converts them to Java
         * arguments, without running the method. A failure here means the call does not match
         * this method, so another overload may be tried.
         *
         * @param parameters The call's parameters
         * @return The arguments for {@link #invoke(Object[])}
         * @throws MCPException If the parameters do not match this method
         */
        public Object[] bind(Builder parameters) throws MCPException {
            MCPTool.validateParameters(parameters, schema, name);
            return convertParametersToArguments(parameters);
        }

        /**
         * Runs the method with arguments produced by {@link #bind(Builder)}. A failure here
         * happened while the tool was running, so the call must not be retried elsewhere.
         *
         * @param args The bound arguments
         * @return The method's result
         * @throws MCPException If the method throws or cannot be invoked
         */
        public Object invoke(Object[] args) throws MCPException {
            try {
                return method.invoke(toolInstance, args);
            } catch (java.lang.reflect.InvocationTargetException e) {
                Throwable cause = e.getTargetException() != null ? e.getTargetException() : e;
                if (cause instanceof MCPException) {
                    throw (MCPException) cause;
                }
                String errorMsg = cause.getMessage() != null ? cause.getMessage() : cause.toString();
                LOGGER.severe("Error executing tool method " + name + ": " + errorMsg);
                throw new MCPException("Error executing tool method " + name + ": " + errorMsg, cause);
            } catch (Exception e) {
                String errorMsg = e.getMessage() != null ? e.getMessage() : e.toString();
                LOGGER.severe("Error executing tool method " + name + ": " + errorMsg);
                throw new MCPException("Error executing tool method " + name + ": " + errorMsg, e);
            }
        }

        /**
         * Maps each {@code @Argument} to a Java parameter. When the class was compiled with
         * {@code -parameters} and every argument key names a parameter, arguments are bound by
         * name, so their declaration order does not matter. Otherwise the i-th {@code @Argument}
         * is bound to the i-th parameter.
         */
        private int[] bindingOrder() {
            java.lang.reflect.Parameter[] javaParams = method.getParameters();
            int[] target = new int[parameters.size()];
            boolean byName = parameters.size() == javaParams.length && javaParams.length > 0;
            for (java.lang.reflect.Parameter p : javaParams) {
                byName &= p.isNamePresent();
            }
            if (byName) {
                for (int i = 0; i < parameters.size() && byName; i++) {
                    target[i] = -1;
                    for (int j = 0; j < javaParams.length; j++) {
                        if (javaParams[j].getName().equals(parameters.get(i).getName())) {
                            target[i] = j;
                            break;
                        }
                    }
                    byName = target[i] >= 0;
                }
            }
            if (!byName) {
                for (int i = 0; i < target.length; i++) {
                    target[i] = i;
                }
            }
            return target;
        }

        private Object[] convertParametersToArguments(Builder parameters) throws MCPException {
            Class<?>[] paramTypes = method.getParameterTypes();
            Object[] args = new Object[paramTypes.length];
            for (int i = 0; i < this.parameters.size(); i++) {
                ParameterInfo paramInfo = this.parameters.get(i);
                String paramName = paramInfo.getName();
                Object value = parameters.get(paramName);
                if (value == null && paramInfo.isRequired()) {
                    throw new MCPException("Missing required parameter: " + paramName);
                }
                int slot = binding[i];
                if (slot < paramTypes.length) {
                    args[slot] = convertValue(value, paramTypes[slot]);
                }
            }
            return args;
        }

        private Object convertValue(Object value, Class<?> targetType) throws MCPException {
            try {
                if (value == null) {
                    return null;
                }
                if (targetType == String.class) {
                    return value.toString();
                } else if (targetType == int.class || targetType == Integer.class) {
                    if (value instanceof Number) {
                        return ((Number) value).intValue();
                    }
                    return Integer.parseInt(value.toString());
                } else if (targetType == long.class || targetType == Long.class) {
                    if (value instanceof Number) {
                        return ((Number) value).longValue();
                    }
                    return Long.parseLong(value.toString());
                } else if (targetType == double.class || targetType == Double.class) {
                    if (value instanceof Number) {
                        return ((Number) value).doubleValue();
                    }
                    return Double.parseDouble(value.toString());
                } else if (targetType == float.class || targetType == Float.class) {
                    if (value instanceof Number) {
                        return ((Number) value).floatValue();
                    }
                    return Float.parseFloat(value.toString());
                } else if (targetType == boolean.class || targetType == Boolean.class) {
                    if (value instanceof Boolean) {
                        return value;
                    }
                    return Boolean.parseBoolean(value.toString());
                } else if (targetType == Builder.class) {
                    if (value instanceof Builder) {
                        return value;
                    }
                    Builder b = new Builder();
                    b.parse(value.toString());
                    return b;
                } else if (targetType == org.tinystruct.data.component.Builders.class) {
                    if (value instanceof org.tinystruct.data.component.Builders) {
                        return value;
                    }
                    org.tinystruct.data.component.Builders b = new org.tinystruct.data.component.Builders();
                    b.parse(value.toString());
                    return b;
                } else if (targetType == Object.class) {
                    return value;
                } else {
                    throw new MCPException("Unsupported parameter type: " + targetType.getName());
                }
            } catch (NumberFormatException | ApplicationException e) {
                throw new MCPException("Invalid number format for parameter: " + e.getMessage());
            }
        }
    }
}
