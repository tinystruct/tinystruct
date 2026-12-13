package org.tinystruct.system.annotation;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

// Action annotation for CLI and web applications
@Retention(RetentionPolicy.RUNTIME)
public @interface Action {
    String value(); // The URI path or command name

    String description() default ""; // Description of the action

    Argument[] arguments() default {}; // Arguments expected by the action

    Argument[] options() default {}; // Command-line options

    String example() default ""; // Description of the action

    Mode mode() default Mode.DEFAULT; // Mark the functionality only available to the specified mode

    boolean isAsync() default false; // Execute the action asynchronously off the server event loop

    enum Mode {
        CLI("CLI"),
        HTTP_GET("GET"),
        HTTP_POST("POST"),
        HTTP_PUT("PUT"),
        HTTP_DELETE("DELETE"),
        HTTP_PATCH("PATCH"),
        HTTP_HEAD("HEAD"),
        HTTP_OPTIONS("OPTIONS"),
        DEFAULT("DEFAULT");

        final String name;

        Mode(String name) {
            this.name = name;
        }

        /**
         * Resolves a {@link Mode} by its protocol/HTTP method name, using an exact-match
         * {@code switch} fast path for standard uppercase HTTP verbs to avoid cloning
         * {@link #values()} on every request, with a case-insensitive fallback.
         *
         * @param name the method or mode name (e.g. {@code "GET"}, {@code "POST"}, {@code "CLI"})
         * @return the matching {@link Mode}, or {@link #DEFAULT} if null or unrecognized
         */
        public static Mode fromName(String name) {
            // Handle null input by returning default
            if (name == null) {
                return DEFAULT;
            }
            switch (name) {
                case "GET": return HTTP_GET;
                case "POST": return HTTP_POST;
                case "PUT": return HTTP_PUT;
                case "DELETE": return HTTP_DELETE;
                case "PATCH": return HTTP_PATCH;
                case "HEAD": return HTTP_HEAD;
                case "OPTIONS": return HTTP_OPTIONS;
                case "CLI": return CLI;
                default: break;
            }
            // Iterate through all enum constants to find a match
            for (Mode mode : values()) {
                if (mode.name.equalsIgnoreCase(name)) {
                    return mode;
                }
            }
            // Return default if no match found
            return DEFAULT;
        }
    }
}

